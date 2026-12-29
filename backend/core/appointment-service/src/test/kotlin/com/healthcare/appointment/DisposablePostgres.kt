package com.healthcare.appointment

import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.boot.SpringApplication
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.EnumerablePropertySource

/** Use the restricted role and the same validated schema as Compose. */
internal class DisposablePostgres(
    port: Int,
    user: String,
    password: String,
    private val ownsRunningDatabase: () -> Boolean
) {
    val properties = mapOf(
        "spring.datasource.url" to "jdbc:postgresql://127.0.0.1:$port/$user",
        "spring.datasource.username" to user,
        "spring.datasource.password" to password,
        "spring.jpa.hibernate.ddl-auto" to "validate",
        "spring.sql.init.mode" to "never"
    )

    fun application(
        settings: Map<String, Any> = emptyMap(),
        source: Class<*> = AppointmentServiceApplication::class.java
    ) = SpringApplication(source).apply {
        setAddCommandLineProperties(false)
        setRegisterShutdownHook(false)
        addInitializers({ context ->
            context.beanFactory.registerSingleton("ownedPostgres", this@DisposablePostgres)
            context.environment.propertySources.addFirst(MapPropertySource("isolated-test", properties + settings))
        })
    }

    fun verify(environment: ConfigurableEnvironment) {
        check(ownsRunningDatabase()) { "Missing proof of disposable PostgreSQL ownership" }
        check(properties.all { (key, expected) -> environment.getProperty(key) == expected }) {
            "Missing or changed PostgreSQL test configuration"
        }
        // A second Hikari URL, JNDI name or JPA connection property can bypass the primary URL.
        val allowed = properties.keys + setOf(
            "spring.datasource.hikari.connection-timeout",
            "spring.datasource.hikari.validation-timeout",
            "spring.datasource.hikari.minimum-idle",
            "spring.datasource.hikari.data-source-properties.connectTimeout",
            "spring.datasource.hikari.data-source-properties.socketTimeout",
            "spring.jpa.open-in-view",
            "spring.jpa.show-sql"
        )
        val keys = environment.propertySources.filterIsInstance<EnumerablePropertySource<*>>()
            .flatMap { it.propertyNames.asList() } + System.getProperties().stringPropertyNames()
        check(keys.none { key ->
            val normalized = key.lowercase().filter(Char::isLetterOrDigit)
            key !in allowed && isPersistenceSetting(normalized)
        }) { "Unexpected database configuration in isolated test" }
    }
}

/** Pin the active local socket. Never run a database on an inherited remote Docker target. */
internal fun withPostgres(executable: String = "docker", test: (DisposablePostgres) -> Unit) {
    val run = UUID.randomUUID().toString().replace("-", "")
    val user = "test_$run"
    val password = UUID.randomUUID().toString()
    val env = mapOf(
        "POSTGRES_DB" to user,
        "POSTGRES_USER" to "postgres",
        "POSTGRES_PASSWORD" to UUID.randomUUID().toString(),
        "DB_USERNAME" to user,
        "DB_PASSWORD" to password
    )

    // All commands return only a short ID, mapping or health result. Never echo Docker diagnostics
    // containing process settings, and keep passwords off the command line.
    fun command(vararg args: String, timeout: Long = 10, variables: Map<String, String> = emptyMap()): String? {
        val builder = ProcessBuilder(executable, *args).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            keys.retainAll(setOf("PATH", "HOME", "XDG_RUNTIME_DIR"))
            putAll(variables)
        }
        val process = try {
            builder.start()
        } catch (failure: IOException) {
            error("Docker CLI unavailable. A local Docker engine is required for integration tests.")
        }
        try {
            check(process.waitFor(timeout, TimeUnit.SECONDS)) { "Docker timed out during PostgreSQL test setup or cleanup" }
            return if (process.exitValue() == 0) process.inputStream.bufferedReader().use { it.readText().trim() } else null
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    val socket = command("context", "inspect", "--format", "{{(index .Endpoints \"docker\").Host}}")
    check(socket != null && socket.startsWith("unix:///")) { "A local Docker Unix socket is required" }
    fun docker(vararg args: String) = command("--host", socket, *args)

    // Gradle runs tests in the module directory. IDEs may use the repository root.
    val cwd = Path.of("").toAbsolutePath()
    val root = if (cwd.endsWith("backend/core/appointment-service")) cwd.parent.parent.parent else cwd
    val init = root.resolve("backend/docker/appointment-service/init.sql")
    check(Files.isRegularFile(init)) { "Missing canonical appointment database initialization SQL" }
    fun launch() = command(
        "--host", socket, "run", "--detach", "--rm", "--tmpfs", "/var/lib/postgresql/data:rw",
        "--mount", "type=bind,source=$init,target=/docker-entrypoint-initdb.d/01-appointments.sql,readonly",
        "--label", "had01.run=$run", "--publish", "127.0.0.1::5432",
        "--env", "POSTGRES_DB", "--env", "POSTGRES_USER", "--env", "POSTGRES_PASSWORD",
        "--env", "DB_USERNAME", "--env", "DB_PASSWORD",
        "postgres:15-alpine", timeout = 120, variables = env
    )
    withPostgresContainer(run, ::launch, { docker(*it.toTypedArray()) }) { id ->
        val binding = docker("port", id, "5432/tcp")
        check(binding != null && binding.startsWith("127.0.0.1:")) { "Expected one loopback PostgreSQL mapping" }
        val port = binding.removePrefix("127.0.0.1:").toInt()
        check(port in 1..65535)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        while (docker("exec", id, "pg_isready", "-q", "-h", "127.0.0.1", "-t", "1", "-U", user, "-d", user) == null) {
            check(docker("inspect", "--format", "{{.State.Running}}", id) == "true") {
                "Disposable PostgreSQL stopped during initialization"
            }
            check(System.nanoTime() < deadline) { "Disposable PostgreSQL did not become ready" }
            Thread.sleep(200)
        }
        test(DisposablePostgres(port, user, password) {
            val proof = "{{.Id}} {{.State.Running}} {{index .Config.Labels \"had01.run\"}} " +
                "{{index .HostConfig.Tmpfs \"/var/lib/postgresql/data\"}}"
            docker("inspect", "--type", "container", "--format", proof, id) == "$id true $run rw" &&
                docker("port", id, "5432/tcp") == binding
        })
    }
}

private val fullContainerId = Regex("[0-9a-f]{64}")

internal fun withPostgresContainer(
    run: String,
    launch: () -> String?,
    docker: (List<String>) -> String?,
    test: (String) -> Unit
) {
    var startedId: String? = null
    // Cover launch itself. Kotlin use suppresses cleanup failures behind an earlier failure.
    Closeable { removePostgresContainer(run, startedId, docker) }.use {
        val id = launch()
        check(id != null && fullContainerId.matches(id)) {
            "Cannot start disposable PostgreSQL 15. Check Docker Desktop and postgres:15-alpine availability."
        }
        startedId = id
        test(id)
    }
}

private fun removePostgresContainer(run: String, startedId: String?, docker: (List<String>) -> String?) {
    // A timed-out launch may leave a created or exited container without returning an ID.
    val filter = startedId?.let { "id=$it" } ?: "label=had01.run=$run"
    val query = listOf(
        "ps", "--all", "--no-trunc", "--filter", filter,
        "--format", """{{.ID}} {{.State}} {{.Label "had01.run"}}"""
    )
    fun lookup() = checkNotNull(docker(query)) { "Cannot verify disposable PostgreSQL cleanup" }
    val row = lookup()
    if (row.isEmpty()) return // Already auto-removed, or launch failed before creation.
    val id = row.substringBefore(' ')
    check(fullContainerId.matches(id) && (startedId == null || id == startedId)) { "Unexpected container ID" }
    val action = when (row) {
        "$id running $run" -> listOf("stop", "-t", "5", id)
        "$id created $run", "$id exited $run", "$id dead $run" -> listOf("rm", id)
        "$id removing $run" -> null
        else -> error("Cannot verify a single owned PostgreSQL container")
    }
    if (action != null) {
        check(docker(action) != null || lookup().isEmpty()) { "Failed to remove disposable PostgreSQL" }
    }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (lookup().isNotEmpty()) {
        check(System.nanoTime() < deadline) { "Disposable PostgreSQL was not removed" }
        Thread.sleep(100)
    }
}

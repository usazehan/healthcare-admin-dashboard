package com.healthcare.appointment

import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource

/** Keep the bootstrap login and Docker diagnostics outside the object registered with Spring. */
internal class DisposablePostgres private constructor(
    properties: Map<String, String>,
    private val openAdmin: (() -> Connection)?,
    private val readLogs: (() -> String)?,
    private val ownsRunningDatabase: () -> Boolean
) {
    val properties: Map<String, String> = Collections.unmodifiableMap(properties.toMap())

    constructor(
        port: Int,
        user: String,
        password: String,
        target: String = UUID.randomUUID().toString().replace("-", ""),
        migrationPassword: String = UUID.randomUUID().toString(),
        openAdmin: (() -> Connection)? = null,
        readLogs: (() -> String)? = null,
        ownsRunningDatabase: () -> Boolean
    ) : this(
        mapOf(
            "spring.datasource.url" to "jdbc:postgresql://127.0.0.1:$port/$user",
            "spring.datasource.username" to user,
            "spring.datasource.password" to password,
            "spring.flyway.url" to "jdbc:postgresql://127.0.0.1:$port/$user",
            "spring.flyway.user" to "migrate_$target",
            "spring.flyway.password" to migrationPassword,
            "db.target.id" to target,
            "spring.jpa.hibernate.ddl-auto" to "validate",
            "spring.sql.init.mode" to "never"
        ), openAdmin, readLogs, ownsRunningDatabase
    )

    fun admin(): Connection {
        check(ownsRunningDatabase())
        return checkNotNull(openAdmin).invoke()
    }

    fun logs(): String {
        check(ownsRunningDatabase())
        return checkNotNull(readLogs).invoke()
    }

    // Deliberately wrong, fresh values for negative tests. Never accept a caller-supplied endpoint.
    fun withWrongPassword(runtime: Boolean = false): DisposablePostgres {
        val key = if (runtime) "spring.datasource.password" else "spring.flyway.password"
        return DisposablePostgres(properties + (key to UUID.randomUUID().toString()), null, null, ownsRunningDatabase)
    }

    fun withWrongTarget() = DisposablePostgres(
        properties + ("db.target.id" to UUID.randomUUID().toString().replace("-", "")), null, null, ownsRunningDatabase
    )

    fun withoutOwnershipProof() = DisposablePostgres(properties, null, null) { false }

    fun application(
        settings: Map<String, Any> = emptyMap(),
        source: Class<*> = AppointmentServiceApplication::class.java
    ): SpringApplication {
        val approved = TestDatabaseSettings(properties, ownsRunningDatabase)
        return SpringApplication(source).apply {
            setAddCommandLineProperties(false)
            setRegisterShutdownHook(false)
            addInitializers({ context ->
                context.beanFactory.registerSingleton("ownedPostgres", approved)
                context.environment.propertySources.addFirst(approved.source)
                context.environment.propertySources.addFirst(MapPropertySource("test-settings", settings))
            })
        }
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
        "POSTGRES_INITDB_ARGS" to "--auth-host=scram-sha-256",
        "DB_USERNAME" to user,
        "DB_PASSWORD" to password,
        "MIGRATION_USERNAME" to "migrate_$run",
        "MIGRATION_PASSWORD" to UUID.randomUUID().toString(),
        "DB_TARGET_ID" to run
    )

    // Keep credentials off the command line. Only the privacy probe captures both log streams.
    fun command(vararg args: String, timeout: Long = 10, variables: Map<String, String> = emptyMap()): String? {
        val builder = ProcessBuilder(executable, *args).redirectError(ProcessBuilder.Redirect.DISCARD)
            .redirectErrorStream("logs" in args)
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
            val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText().trim() } }
            check(process.waitFor(timeout, TimeUnit.SECONDS)) { "Docker timed out during PostgreSQL test setup or cleanup" }
            return if (process.exitValue() == 0) output.get(5, TimeUnit.SECONDS) else null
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
        *env.keys.flatMap { listOf("--env", it) }.toTypedArray(),
        "postgres:15-alpine", "postgres", "-c", "log_min_messages=panic", "-c", "log_min_error_statement=panic",
        "-c", "log_statement=none", timeout = 120, variables = env
    )
    withPostgresContainer(run, ::launch, { docker(*it.toTypedArray()) }) { id ->
        val binding = docker("port", id, "5432/tcp")
        check(binding != null && binding.startsWith("127.0.0.1:")) { "Expected one loopback PostgreSQL mapping" }
        val port = binding.removePrefix("127.0.0.1:").toInt()
        check(port in 1..65535)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
        val probe = """PGPASSWORD="${'$'}DB_PASSWORD" PGCONNECT_TIMEOUT=2 PGOPTIONS='-c statement_timeout=2000'
            |export PGPASSWORD PGCONNECT_TIMEOUT PGOPTIONS
            |exec psql -XqwAt -h 127.0.0.1 -U "${'$'}DB_USERNAME" -d "${'$'}POSTGRES_DB" -c 'SELECT 1'""".trimMargin()
        while (docker("exec", id, "sh", "-ec", probe) != "1") {
            check(docker("inspect", "--format", "{{.State.Running}}", id) == "true") {
                "Disposable PostgreSQL stopped during initialization"
            }
            check(System.nanoTime() < deadline) { "Disposable PostgreSQL did not become ready" }
            Thread.sleep(200)
        }
        fun admin(): Connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:$port/$user", Properties().apply {
            setProperty("user", "postgres")
            setProperty("password", env.getValue("POSTGRES_PASSWORD"))
            setProperty("connectTimeout", "2")
            setProperty("loginTimeout", "4")
            setProperty("socketTimeout", "15")
        })

        test(DisposablePostgres(port, user, password, run, env.getValue("MIGRATION_PASSWORD"), ::admin, {
            checkNotNull(docker("logs", id)) { "Unable to verify PostgreSQL log privacy" }
        }) {
            val proof = "{{.Id}} {{.State.Running}} {{.Config.Image}} {{index .Config.Labels \"had01.run\"}} " +
                "{{index .HostConfig.Tmpfs \"/var/lib/postgresql/data\"}}"
            docker("inspect", "--type", "container", "--format", proof, id) == "$id true postgres:15-alpine $run rw" &&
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

package com.healthcare.appointment

import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Collections
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource

// Only the real launch path below can issue this capability. The synthetic constructor
// used by configuration tests cannot turn an arbitrary endpoint into a rehearsal target.
private class RunningFixture(val restart: () -> Unit, private val verify: () -> Boolean) : () -> Boolean {
    override fun invoke() = verify()
}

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
        val connection = checkNotNull(openAdmin).invoke()
        try {
            connection.prepareStatement(
                """SELECT current_user='postgres' AND session_user=current_user AND current_database()=?
                       AND count(*)=1 AND bool_and(target_id=? AND runtime_user=current_database() AND migration_user=?)
                   FROM bootstrap.target"""
            ).use { query ->
                query.setString(1, properties.getValue("spring.datasource.username"))
                query.setString(2, properties.getValue("db.target.id"))
                query.setString(3, properties.getValue("spring.flyway.user"))
                query.executeQuery().use { check(it.next() && it.getBoolean(1) && !it.next()) }
            }
            return connection
        } catch (_: Exception) {
            connection.close()
            error("Disposable administration target rejected")
        }
    }

    fun logs(): String {
        check(ownsRunningDatabase())
        return checkNotNull(readLogs).invoke()
    }

    fun restartServer() {
        migrator().close()
        (ownsRunningDatabase as RunningFixture).restart()
        migrator().close()
    }

    fun runtime() = restricted(migration = false)
    fun migrator() = restricted(migration = true)

    private fun restricted(migration: Boolean): Connection {
        if (ownsRunningDatabase !is RunningFixture || !ownsRunningDatabase()) {
            throw SQLException("Missing disposable ownership", "08004")
        }
        val runtime = properties.getValue("spring.datasource.username")
        val role = if (migration) properties.getValue("spring.flyway.user") else runtime
        val target = properties.getValue("db.target.id")
        val connection = DriverManager.getConnection(properties.getValue("spring.datasource.url"), Properties().apply {
            setProperty("user", role)
            setProperty("password", properties.getValue(if (migration) "spring.flyway.password" else "spring.datasource.password"))
            setProperty("loginTimeout", "4")
            setProperty("connectTimeout", "2")
            setProperty("socketTimeout", "15")
            setProperty("options", "-c statement_timeout=8000 -c lock_timeout=3000 -c timezone=UTC")
        })
        try {
            // Runtime has no bootstrap access. Its private database and login both encode the target.
            val identity = if (migration) {
                """(SELECT count(*) = 1 AND bool_and(target_id = ? AND runtime_user = current_database()
                          AND migration_user = current_user) FROM bootstrap.target)
                   AND (SELECT relowner = 'postgres'::regrole AND relkind = 'r' FROM pg_class
                        WHERE oid = 'bootstrap.target'::regclass)
                   AND NOT has_table_privilege('bootstrap.target','INSERT,UPDATE,DELETE,TRIGGER,TRUNCATE,REFERENCES')
                   AND NOT has_schema_privilege('bootstrap','CREATE')"""
            } else {
                "current_user = 'test_' || ? AND NOT has_schema_privilege('bootstrap', 'USAGE,CREATE')"
            }
            connection.prepareStatement(
                """SELECT current_setting('server_version_num')::int / 10000 = 15
                    AND current_database() = ? AND current_schema = 'public' AND session_user = current_user
                    AND current_user = ? AND has_schema_privilege('public','CREATE') = ?
                    AND EXISTS (SELECT FROM pg_extension WHERE extname = 'btree_gist'
                                AND extnamespace = 'bootstrap'::regnamespace)
                    AND NOT has_database_privilege(current_database(),'CREATE,TEMP')
                    AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
                    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = pg_roles.oid)
                    AND $identity FROM pg_roles WHERE rolname = current_user"""
            ).use { query ->
                query.setString(1, runtime)
                query.setString(2, role)
                query.setBoolean(3, migration)
                query.setString(4, target)
                query.executeQuery().use { check(it.next() && it.getBoolean(1) && !it.next()) }
            }
            // The startup option alone did not establish UTC on the physical rehearsal sessions.
            connection.createStatement().use { statement ->
                fun isUtc() = statement.executeQuery("SHOW TimeZone").use { it.next() && it.getString(1) == "UTC" }
                if (!isUtc()) statement.execute("SET SESSION TIME ZONE 'UTC'")
                check(isUtc())
            }
            return connection
        } catch (_: Exception) {
            connection.close()
            throw SQLException("Disposable target rejected", "3D000")
        }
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
internal fun withPostgres(
    executable: String = "docker",
    restartable: Boolean = false,
    test: (DisposablePostgres) -> Unit
) {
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
    // Keep PID 1 and tmpfs alive across one explicitly requested postmaster exit.
    // The entrypoint skips initialization on the second start. Ordinary tests still run it directly.
    val supervisor = """
        trap 'kill -INT "${'$'}child"; wait "${'$'}child"; exit' INT TERM
        docker-entrypoint.sh "$@" &
        child=$!
        wait "${'$'}child" || exit 1
        test -f /tmp/restart-request || exit 1
        # Give pg_ctl time to observe a fully stopped postmaster before a new PID file appears.
        until test -f /tmp/restart-release; do sleep 0.1; done
        exec docker-entrypoint.sh "$@"
    """.trimIndent()
    val entry = if (restartable) arrayOf("sh", "-ec", supervisor, "supervisor") else emptyArray()
    fun launch() = command(
        "--host", socket, "run", "--detach", "--rm", "--tmpfs", "/var/lib/postgresql/data:rw",
        "--mount", "type=bind,source=$init,target=/docker-entrypoint-initdb.d/01-appointments.sql,readonly",
        "--label", "had01.run=$run", "--publish", "127.0.0.1::5432",
        *env.keys.flatMap { listOf("--env", it) }.toTypedArray(),
        "postgres:15-alpine", *entry, "postgres", "-c", "log_min_messages=panic", "-c", "log_min_error_statement=panic",
        "-c", "log_statement=none", timeout = 120, variables = env
    )
    withPostgresContainer(run, ::launch, { docker(*it.toTypedArray()) }) { id ->
        val binding = docker("port", id, "5432/tcp")
        check(binding != null && binding.startsWith("127.0.0.1:")) { "Expected one loopback PostgreSQL mapping" }
        val port = binding.removePrefix("127.0.0.1:").toInt()
        check(port in 1..65535)
        val probe = """PGPASSWORD="${'$'}DB_PASSWORD" PGCONNECT_TIMEOUT=2 PGOPTIONS='-c statement_timeout=2000'
            |export PGPASSWORD PGCONNECT_TIMEOUT PGOPTIONS
            |exec psql -XqwAt -h 127.0.0.1 -U "${'$'}DB_USERNAME" -d "${'$'}POSTGRES_DB" -c 'SELECT 1'""".trimMargin()
        fun awaitServer() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            while (docker("exec", id, "sh", "-ec", probe) != "1") {
                check(docker("inspect", "--format", "{{.State.Running}}", id) == "true") {
                    "Disposable PostgreSQL stopped during initialization"
                }
                check(System.nanoTime() < deadline) { "Disposable PostgreSQL did not become ready" }
                Thread.sleep(200)
            }
        }
        awaitServer()
        fun restart() {
            check(restartable)
            val stop = """touch /tmp/restart-request && exec pg_ctl -D "${'$'}PGDATA" -m fast -w -t 8 stop"""
            check(docker("exec", "--user", "postgres", id, "sh", "-ec", stop) != null) { "Postmaster stop failed" }
            check(docker("exec", id, "touch", "/tmp/restart-release") != null) { "Postmaster release failed" }
            awaitServer()
        }
        fun admin(): Connection = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:$port/$user", Properties().apply {
            setProperty("user", "postgres")
            setProperty("password", env.getValue("POSTGRES_PASSWORD"))
            setProperty("connectTimeout", "2")
            setProperty("loginTimeout", "4")
            setProperty("socketTimeout", "15")
            setProperty("options", "-c statement_timeout=8000 -c lock_timeout=3000")
        })

        test(DisposablePostgres(port, user, password, run, env.getValue("MIGRATION_PASSWORD"), ::admin, {
            checkNotNull(docker("logs", id)) { "Unable to verify PostgreSQL log privacy" }.also {
                check(env.getValue("POSTGRES_PASSWORD") !in it)
            }
        }, RunningFixture(::restart) {
            val proof = "{{.Id}} {{.State.Running}} {{.Config.Image}} {{index .Config.Labels \"had01.run\"}} " +
                "{{index .HostConfig.Tmpfs \"/var/lib/postgresql/data\"}}"
            docker("inspect", "--type", "container", "--format", proof, id) == "$id true postgres:15-alpine $run rw" &&
                docker("port", id, "5432/tcp") == binding
        }))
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

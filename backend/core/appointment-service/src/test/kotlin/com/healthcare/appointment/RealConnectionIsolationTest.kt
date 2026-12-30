package com.healthcare.appointment

import com.healthcare.appointment.config.V1Settings
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Path
import java.sql.Connection
import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertThrowsExactly
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationInitializer
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.core.env.AbstractEnvironment
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.SimpleCommandLinePropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.core.io.ClassPathResource

/** Exercise real Boot, PostgreSQL and JDBC. The forbidden listener has no database or protocol handler. */
@ExtendWith(OutputCaptureExtension::class)
class RealConnectionIsolationTest {
    @Test
    fun productionV1SettingsRejectUnauthorizedConfiguration() {
        val approved = "jdbc:postgresql://db:5432/healthcare"
        val redirected = "jdbc:postgresql://127.0.0.1:1/healthcare"
        val compose = mapOf(
            "SPRING_DATASOURCE_URL" to approved,
            "SPRING_DATASOURCE_USERNAME" to "synthetic_runtime",
            "SPRING_DATASOURCE_PASSWORD" to "synthetic-runtime-only",
            "SPRING_FLYWAY_URL" to approved,
            "SPRING_FLYWAY_USER" to "synthetic_migrator",
            "SPRING_FLYWAY_PASSWORD" to "synthetic-migration-only",
            "DB_TARGET_ID" to "a".repeat(32)
        )

        // Start with no inherited sources. Keep Boot's real YAML origins below the Compose inputs.
        fun environment(vararg changes: Pair<String, String>): ConfigurableEnvironment =
            object : AbstractEnvironment() {}.apply {
                val sourceName = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
                propertySources.addLast(SystemEnvironmentPropertySource(sourceName, compose + changes))
                val yaml = ClassPathResource("application.yml")
                propertySources.addLast(YamlPropertySourceLoader().load("application.yml", yaml).single())
            }

        // The production processor checks the definition before any bean is instantiated.
        fun factory() = DefaultListableBeanFactory().apply {
            registerBeanDefinition("flywayInitializer", RootBeanDefinition(FlywayMigrationInitializer::class.java))
        }

        val control = environment()
        val settings = V1Settings().apply { setEnvironment(control) }
        settings.postProcessBeanFactory(factory())
        assertEquals(approved, settings.url)
        assertEquals(approved, control.getRequiredProperty("spring.flyway.url"))
        assertTrue(settings.runtime == "synthetic_runtime" && settings.migrator == "synthetic_migrator")

        fun rejected(label: String, environment: ConfigurableEnvironment) {
            val guard = V1Settings().apply { setEnvironment(environment) }
            val beans = factory()
            val failure = assertThrowsExactly(
                IllegalStateException::class.java, { guard.postProcessBeanFactory(beans) }, label
            )
            assertEquals("V1 configuration rejected", failure.message, label)
        }

        assertAll(
            "Production V1 configuration",
            {
                // Keep both URLs equal so only the target changes.
                val other = environment("SPRING_DATASOURCE_URL" to redirected, "SPRING_FLYWAY_URL" to redirected)
                rejected("redirected URL", other)
            },
            {
                val extra = environment("SPRING_DATASOURCE_HIKARI_JDBC_URL" to redirected)
                assertEquals(redirected, extra.getRequiredProperty("spring.datasource.hikari.jdbc-url"))
                rejected("additional Hikari URL", extra)
            },
            { rejected("blank migration password", environment("SPRING_FLYWAY_PASSWORD" to " ")) },
            {
                val runtimePassword = compose.getValue("SPRING_DATASOURCE_PASSWORD")
                rejected("matching passwords", environment("SPRING_FLYWAY_PASSWORD" to runtimePassword))
            },
            {
                val overridden = environment()
                val commandLine = SimpleCommandLinePropertySource("--spring.flyway.url=$approved")
                overridden.propertySources.addFirst(commandLine)
                assertSame(commandLine, overridden.propertySources.first())
                assertEquals(approved, commandLine.getProperty("spring.flyway.url"))
                assertEquals(approved, overridden.getRequiredProperty("spring.flyway.url"))
                rejected("same-value command-line override", overridden)
            }
        )
    }

    @Test
    fun bootRejectsUnownedAndRedirectedConnections(output: CapturedOutput) {
        withPostgres { database ->
            withForbiddenEndpoint { forbidden ->
                val settings = database.properties
                database.admin().use { observer ->
                    observer.createStatement().use { it.execute("SELECT pg_stat_force_next_flush()") }
                    val before = observer.sessions()
                    reject(database.withoutOwnershipProof().application(ports), "Missing proof of disposable PostgreSQL ownership")
                    val overrides = listOf(
                        "spring.datasource.url" to forbidden,
                        "spring.flyway.url" to forbidden,
                        "spring.flyway.url" to settings.getValue("spring.flyway.url") + "?options=-c%20search_path=other",
                        "spring.flyway.url" to settings.getValue("spring.flyway.url"), // Even an identical untrusted copy.
                        "spring.flyway.jdbc-properties.serverName" to forbidden,
                        "spring.datasource.hikari.jdbc-url" to forbidden,
                        "spring.jpa.properties.hibernate.connection.url" to forbidden,
                        "spring.main.lazy-initialization" to "true",
                        "spring.data.jpa.repositories.bootstrap-mode" to "lazy",
                        "spring.flyway.enabled" to "false",
                        "spring.flyway.baseline-on-migrate" to "true",
                        "spring.flyway.user" to settings.getValue("spring.datasource.username"),
                        "spring.flyway.user" to " ",
                        "spring.flyway.password" to ""
                    )
                    for ((key, value) in overrides) {
                        val reason = if (key == "spring.datasource.url") missing else unexpected
                        reject(database.application(ports + (key to value)), reason)
                    }
                    for (key in listOf("spring.flyway.user", "spring.flyway.password")) {
                        val application = database.application(ports)
                        application.addInitializers({
                            it.environment.propertySources.replace("isolated-test", MapPropertySource("isolated-test", settings - key))
                        })
                        reject(application, unexpected)
                    }
                    val opaque = database.application(ports)
                    opaque.addInitializers({ context ->
                        context.environment.propertySources.addFirst(object : PropertySource<Any>("opaque", Any()) {
                            override fun getProperty(name: String) =
                                if (name == "spring.datasource.hikari.jdbc-url") forbidden else null
                        })
                    })
                    reject(opaque, unexpected)
                    assertEquals(before, observer.sessions(), "Invalid configuration opened a database session")
                }

                val wrongMigration = database.withWrongPassword()
                val wrongRuntime = database.withWrongPassword(runtime = true)
                val wrongTarget = database.withWrongTarget()
                reject(wrongMigration.application(ports), "V1 authentication failed")
                reject(wrongRuntime.application(ports), "V1 authentication failed")
                reject(wrongTarget.application(ports), "V1 target rejected")
                verifyFreshStart(database)
                val logs = output.all + database.logs()
                val markers = listOf(database, wrongMigration, wrongRuntime, wrongTarget).flatMap { fixture ->
                    fixture.properties.filterKeys { it.startsWith("spring.datasource.") ||
                        it.startsWith("spring.flyway.") || it == "db.target.id" }.values
                }
                assertTrue((markers + listOf("jdbc:postgresql:", "PSQLException", "password authentication failed"))
                    .none { it in logs }, "Unexpected sensitive connection diagnostics")
            }
        }
    }

    @Test
    fun directJvmCannotRedirectMigration() {
        withForbiddenEndpoint { forbidden ->
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val classpath = System.getProperty("had.test.classpath", System.getProperty("java.class.path"))
            val child = ProcessBuilder(
                java, "-cp", classpath, "-Dspring.flyway.url=$forbidden", javaClass.name
            ).apply {
                environment().keys.retainAll(setOf("PATH", "HOME", "XDG_RUNTIME_DIR"))
                environment()["SPRING_FLYWAY_URL"] = forbidden
                environment()["SPRING_DATASOURCE_URL"] = forbidden
                redirectOutput(ProcessBuilder.Redirect.DISCARD)
                redirectError(ProcessBuilder.Redirect.DISCARD)
            }.start()
            try {
                assertTrue(child.waitFor(150, SECONDS), "Direct Boot probe timed out")
                assertEquals(0, child.exitValue(), "Direct Boot isolation probe failed")
            } finally {
                if (child.isAlive) child.destroyForcibly().waitFor(5, SECONDS)
            }
        }
    }

    private fun withForbiddenEndpoint(test: (String) -> Unit) {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 32, loopback).use { trap ->
            // Prove that the socket accepts a known connection. All later attempts queue until checked.
            trap.soTimeout = 2000
            Socket(loopback, trap.localPort).use { control ->
                trap.accept().use { assertEquals(control.localPort, it.port) }
            }
            test("jdbc:postgresql://127.0.0.1:${trap.localPort}/forbidden")
            trap.soTimeout = 300
            assertThrows(SocketTimeoutException::class.java) { trap.accept().close() }
        }
    }

    companion object {
        private val ports = mapOf("server.port" to 0, "grpc.server.port" to 0)
        private const val missing = "Missing or changed PostgreSQL test configuration"
        private const val unexpected = "Unexpected database configuration in isolated test"

        private fun reject(application: SpringApplication, reason: String) {
            val failure = assertThrows(Exception::class.java) { application.run().close() }
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message == reason }, reason)
        }

        private fun Connection.sessions(): Long = createStatement().use { statement ->
            statement.executeQuery("SELECT sessions FROM pg_stat_database WHERE datname = current_database()").use {
                check(it.next())
                it.getLong(1)
            }
        }

        private fun verifyFreshStart(database: DisposablePostgres) {
            database.admin().use { observer ->
                observer.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM pg_class WHERE relnamespace = 'public'::regnamespace").use {
                        check(it.next() && it.getLong(1) == 0L)
                    }
                }
                database.application(ports).run().use { context ->
                    context.getBean(DataSource::class.java).connection.use { runtime ->
                        check(runtime.metaData.userName == database.properties.getValue("spring.datasource.username"))
                    }
                    observer.createStatement().use { statement ->
                        statement.executeQuery("SELECT installed_by FROM public.flyway_schema_history WHERE success").use {
                            check(it.next() && it.getString(1) == database.properties.getValue("spring.flyway.user"))
                            check(!it.next())
                        }
                    }
                }
            }
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val forbidden = checkNotNull(System.getenv("SPRING_FLYWAY_URL"))
            check(System.getenv("SPRING_DATASOURCE_URL") == forbidden)
            withPostgres { database ->
                // Raw JVM properties are rejected even after the inherited Spring sources are stripped.
                check(System.getProperty("spring.flyway.url") == forbidden)
                reject(database.application(ports), unexpected)
                System.clearProperty("spring.flyway.url")
                System.setProperty("flyway.url", forbidden)
                reject(database.application(ports), unexpected)
                System.clearProperty("flyway.url")
                System.setProperty("hikaricp.configurationFile", "forbidden")
                reject(database.application(ports), unexpected)
                System.clearProperty("hikaricp.configurationFile")
                // The OS overrides are still present. Only the verified fixture may reach PostgreSQL.
                verifyFreshStart(database)
            }
        }
    }
}

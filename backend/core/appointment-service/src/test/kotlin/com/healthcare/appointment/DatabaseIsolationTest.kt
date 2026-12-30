package com.healthcare.appointment

import java.nio.file.Path
import java.sql.SQLException
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.springframework.beans.factory.BeanCreationException
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.mock.env.MockEnvironment

class DatabaseIsolationTest {
    @Test
    fun defaultConfigHasNoDatabaseFallbackOrAutomaticDdl() {
        // Load the actual packaged YAML without the disposable test overrides or a database.
        GenericApplicationContext().use { context ->
            context.environment = MockEnvironment().withProperty("spring.config.location", "classpath:/application.yml")
            ConfigDataApplicationContextInitializer().initialize(context)
            val environment = context.environment
            val defaults = Binder.get(environment).bind("spring.datasource", DataSourceProperties::class.java)
                .orElseGet(::DataSourceProperties)
            assertTrue(defaults.url == null && defaults.username == null && defaults.password == null)
            assertTrue(defaults.jndiName == null)
            assertFalse(environment.getProperty("spring.jpa.generate-ddl", Boolean::class.java, false))
            assertFalse(environment.containsProperty("spring.datasource.hikari.jdbc-url"))
            assertFalse(environment.containsProperty("spring.datasource.hikari.data-source-class-name"))
            assertEquals("validate", environment.getRequiredProperty("spring.jpa.hibernate.ddl-auto"))
            assertEquals("never", environment.getRequiredProperty("spring.sql.init.mode"))
            // Also reject alternative JPA, pool or initialization routes, without printing values.
            val keys = environment.propertySources.filterIsInstance<org.springframework.core.env.EnumerablePropertySource<*>>()
                .flatMap { it.propertyNames.asList() }
            assertTrue(keys.none { it.startsWith("spring.jpa.properties.") || it.startsWith("spring.datasource.hikari.") &&
                it.substringAfter("hikari.") !in setOf("connection-timeout", "validation-timeout", "minimum-idle",
                    "data-source-properties.connectTimeout", "data-source-properties.socketTimeout") })
            defaults.setBeanClassLoader(javaClass.classLoader)
            defaults.afterPropertiesSet()
            assertThrows(BeanCreationException::class.java) { defaults.determineUrl() }
        }
    }

    @Test
    fun missingDockerFailsBeforeApplicationStartup() {
        var started = false
        val failure = assertThrows(IllegalStateException::class.java) {
            withPostgres(executable = "/dev/null/missing-docker") { started = true }
        }
        assertFalse(started)
        assertEquals("Docker CLI unavailable. A local Docker engine is required for integration tests.", failure.message)
    }

    @Test
    fun missingDatasourceFailsBeforeRefresh() {
        val database = DisposablePostgres(1, "synthetic", "unused") { true }
        val application = SpringApplication(JdbcProbe::class.java)
        application.addInitializers({
            it.beanFactory.registerSingleton("ownedPostgres", TestDatabaseSettings(database.properties) { true })
        })
        expectRejection(application, "Missing or changed PostgreSQL test configuration")
    }

    @Test
    fun redirectedDatasourceFailsBeforeRefresh() {
        val external = "jdbc:postgresql://unreachable.invalid:5432/forbidden"
        reject("Missing or changed PostgreSQL test configuration", mapOf("spring.datasource.url" to external))
        for (key in listOf("spring.datasource.hikari.jdbc-url", "spring.jpa.properties.hibernate.connection.url")) {
            reject("Unexpected database configuration in isolated test", mapOf(key to external))
        }
        reject("Missing or changed PostgreSQL test configuration", mapOf("spring.jpa.hibernate.ddl-auto" to "update"))
    }

    @Test
    fun missingContainerProofFailsBeforeRefresh() {
        reject("Missing proof of disposable PostgreSQL ownership", ownsDatabase = false)
    }

    @Test
    fun unconfiguredBootTestCannotInitializeDatabase() {
        expectRejection(SpringApplication(JdbcProbe::class.java), "Use withPostgres for Spring Boot tests")
    }

    @Test
    fun inheritedConfigurationCannotRedirectDisposableDatabase() {
        val database = DisposablePostgres(1, "synthetic", "unused") { true }
        val environment = StandardEnvironment()
        environment.propertySources.replace("systemProperties", MapPropertySource("systemProperties", mapOf(
            "spring.datasource.url" to "forbidden", "spring.jpa.hibernate.ddl-auto" to "update",
            "spring.flyway.url" to "forbidden", "flyway.url" to "forbidden",
            "spring.profiles.active" to "forbidden", "spring.config.location" to "file:/forbidden",
            "spring.application.json" to """{"spring":{"datasource":{"url":"forbidden"}}}""",
            "unrelated.setting" to "retained"
        )))
        val application = database.application(source = NoDatabase::class.java)
        application.setEnvironment(environment)
        application.webApplicationType = WebApplicationType.NONE
        application.run().use {
            assertTrue(it.environment.getProperty("spring.datasource.url") == database.properties["spring.datasource.url"])
            checkFixtureUrl(it.environment, database)
            assertFalse(it.environment.containsProperty("flyway.url"))
            assertFalse("forbidden" in it.environment.activeProfiles)
            assertEquals("retained", it.environment.getProperty("unrelated.setting"))
        }
    }

    @ParameterizedTest(name = "rejectsMigrationOverride: {0}")
    @CsvSource(
        "spring-url, spring.flyway.url, forbidden",
        "spring-user, SPRING_FLYWAY_USER, synthetic",
        "spring-password, Spring-Flyway-Password, unused",
        "spring-enable, spring.flyway.enabled, true",
        "spring-disable, spring.flyway.enabled, false",
        "spring-baseline, spring.flyway.baseline-on-migrate, true",
        "native-url, flyway.url, forbidden",
        "native-user, FLYWAY_USER, synthetic",
        "native-password, Flyway-Password, unused",
        "native-enable, flyway.enabled, true",
        "native-disable, flyway.enabled, false",
        "native-baseline, FLYWAY_BASELINE_ON_MIGRATE, true"
    )
    fun rejectsMigrationOverride(scenario: String, key: String, value: String) {
        require(scenario.isNotBlank())
        reject("Unexpected database configuration in isolated test", mapOf(key to value))
    }

    @Test
    fun gradleWorkerFiltersInheritedSettings() {
        assumeTrue(System.getProperty("had.test.launchControl") != null, "Requires a Gradle test worker")
        // Read the worker's OS environment directly, before starting Spring.
        assertTrue(inherited.keys.none { System.getenv(it) != null })
        if (java.lang.Boolean.getBoolean("had.test.launchControl")) {
            assertTrue(System.getenv("HAD_ISOLATION_CONTROL") == "retained")
        }
    }

    @ParameterizedTest(name = "directLaunch: {0}")
    @ValueSource(strings = ["os-environment", "spring-property", "native-property"])
    fun directLaunch(scenario: String) {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("had.test.classpath", System.getProperty("java.class.path"))
        val command = mutableListOf(java, "-cp", classpath)
        propertyKey(scenario)?.let { command.add("-D$it=forbidden") }
        val child = ProcessBuilder(command + listOf(javaClass.name, scenario)).apply {
            environment().clear()
            if (scenario == "os-environment") environment().putAll(inherited)
            environment()["HAD_ISOLATION_CONTROL"] = "retained"
            redirectOutput(ProcessBuilder.Redirect.DISCARD)
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Isolation probe timed out")
            assertEquals(0, child.exitValue(), "Isolation probe failed")
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    companion object {
        private val inherited = mapOf(
            "SPRING_FLYWAY_URL" to "forbidden", "FLYWAY_URL" to "forbidden",
            "DB_TARGET_ID" to "forbidden", "MIGRATION_USERNAME" to "synthetic", "MIGRATION_PASSWORD" to "unused",
            "POSTGRES_PASSWORD" to "unused", "DB_USERNAME" to "synthetic", "DB_PASSWORD" to "unused",
            "spring.flyway.user" to "synthetic", "Flyway-Password" to "unused",
            "Spring-Flyway-Enabled" to "true", "flyway.baselineOnMigrate" to "true",
            "SPRING_DATASOURCE_URL" to "forbidden", "spring.datasource.hikari.jdbc-url" to "forbidden",
            "SPRING_JPA_HIBERNATE_DDL_AUTO" to "update", "SPRING_SQL_INIT_MODE" to "always",
            "SPRING_PROFILES_ACTIVE" to "forbidden", "SPRING_CONFIG_IMPORT" to "classpath:/missing-probe.yml",
            "SPRING_APPLICATION_JSON" to """{"probe":{"imported":true}}"""
        )

        private fun propertyKey(scenario: String) = when (scenario) {
            "os-environment" -> null
            "spring-property" -> "spring.flyway.url"
            "native-property" -> "flyway.url"
            else -> error("Unknown isolation scenario")
        }

        private fun checkFixtureUrl(environment: ConfigurableEnvironment, database: DisposablePostgres) {
            val key = "spring.flyway.url"
            val expected = database.properties.getValue("spring.datasource.url")
            val sources = environment.propertySources
            check(sources["systemProperties"]?.containsProperty(key) == false)
            check(sources["systemEnvironment"]?.containsProperty(key) == false)
            check(sources["isolated-test"]?.getProperty(key) == expected)
            check(environment.getProperty(key) == expected)
        }

        // Direct JVM entry point. Use the registered Boot hooks, with no Gradle worker filtering.
        @JvmStatic
        fun main(args: Array<String>) {
            val key = propertyKey(args.single())
            val database = DisposablePostgres(1, "synthetic", "unused") { true }
            if (key != null) {
                check(System.getProperty(key) == "forbidden")
                val application = database.application(source = JdbcProbe::class.java)
                application.addInitializers({
                    checkFixtureUrl(it.environment, database)
                    check(!it.environment.containsProperty("flyway.url"))
                })
                DatabaseIsolationTest().expectRejection(application, "Unexpected database configuration in isolated test")
                // The ownership check also inspects raw JVM properties, independent of Spring.
                check(System.getProperty(key) == "forbidden")
                return
            }

            check(System.getenv("HAD_ISOLATION_CONTROL") == "retained")
            check(inherited.all { (name, value) -> System.getenv(name) == value })
            val application = database.application(source = NoDatabase::class.java)
            application.webApplicationType = WebApplicationType.NONE
            application.run().use { context ->
                val environment = context.environment
                val source = environment.propertySources.get(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)
                check(source != null && inherited.keys.none(source::containsProperty))
                checkFixtureUrl(environment, database)
                check(!environment.containsProperty("flyway.url"))
                check(!environment.containsProperty("probe.imported") && "forbidden" !in environment.activeProfiles)
                check(environment.getProperty("HAD_ISOLATION_CONTROL") == "retained")
                check(database.properties.all { (name, value) -> environment.getProperty(name) == value })
                check(inherited.all { (name, value) -> System.getenv(name) == value })
            }
        }
    }

    class NoDatabase
    class JdbcProbe(dataSource: DataSource) {
        init { dataSource.connection.close() }
    }

    private fun reject(reason: String, overrides: Map<String, Any> = emptyMap(), ownsDatabase: Boolean = true) {
        val database = DisposablePostgres(1, "synthetic", "unused") { ownsDatabase }
        expectRejection(database.application(overrides, JdbcProbe::class.java), reason)
    }

    // Exercise Boot's real refresh path with a connection trap, never a network-capable datasource.
    private fun expectRejection(application: SpringApplication, reason: String) {
        val trap = Mockito.mock(DataSource::class.java)
        Mockito.`when`(trap.connection).thenThrow(SQLException("Unexpected database initialization"))
        application.webApplicationType = WebApplicationType.NONE
        application.setRegisterShutdownHook(false)
        application.addInitializers({ it.beanFactory.registerSingleton("dataSource", trap) })
        val failure = assertThrows(IllegalStateException::class.java) { application.run().close() }
        assertEquals(reason, failure.message)
        Mockito.verifyNoInteractions(trap)
    }
}

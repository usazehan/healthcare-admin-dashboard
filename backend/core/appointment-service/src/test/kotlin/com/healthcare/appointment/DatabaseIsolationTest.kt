package com.healthcare.appointment

import java.sql.SQLException
import javax.sql.DataSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.beans.factory.BeanCreationException
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.context.support.GenericApplicationContext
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
        application.addInitializers({ it.beanFactory.registerSingleton("ownedPostgres", database) })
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
            "spring.profiles.active" to "forbidden", "spring.config.location" to "file:/forbidden",
            "spring.application.json" to """{"spring":{"datasource":{"url":"forbidden"}}}""",
            "unrelated.setting" to "retained"
        )))
        val application = database.application(source = NoDatabase::class.java)
        application.setEnvironment(environment)
        application.webApplicationType = WebApplicationType.NONE
        application.run().use {
            assertTrue(it.environment.getProperty("spring.datasource.url") == database.properties["spring.datasource.url"])
            assertFalse("forbidden" in it.environment.activeProfiles)
            assertEquals("retained", it.environment.getProperty("unrelated.setting"))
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

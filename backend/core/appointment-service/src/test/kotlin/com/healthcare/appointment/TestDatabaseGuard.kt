package com.healthcare.appointment

import com.healthcare.appointment.config.V1Settings
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.Ordered
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource

/** Test classpath only. Boot discovers both hooks even when the IDE launches a single test. */
class TestDatabaseGuard :
    EnvironmentPostProcessor, ApplicationContextInitializer<ConfigurableApplicationContext>, Ordered {
    override fun getOrder() = Ordered.HIGHEST_PRECEDENCE

    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val sources = environment.propertySources
        // Strip inherited settings before Boot loads JSON, profiles or external config files.
        val inherited = listOf(
            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME,
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME
        )
        for (name in inherited) {
            val source = sources[name] as? EnumerablePropertySource<*> ?: continue
            val safe = source.propertyNames.filterNot { key ->
                val normalized = key.lowercase().filter(Char::isLetterOrDigit)
                isPersistenceSetting(normalized) || normalized.startsWith("springconfig") ||
                    normalized.startsWith("springprofiles") || normalized.startsWith("springapplicationjson")
            }.associateWith { source.getProperty(it)!! }
            sources.replace(name, if (source is SystemEnvironmentPropertySource) {
                SystemEnvironmentPropertySource(name, safe)
            } else {
                MapPropertySource(name, safe)
            })
        }
        sources.addFirst(MapPropertySource("test-config", mapOf("spring.config.location" to "classpath:/application.yml")))
    }

    override fun initialize(context: ConfigurableApplicationContext) {
        // Recheck after all initializers and test overrides, before any datasource or JPA bean.
        context.addBeanFactoryPostProcessor { factory ->
            val database = factory.getSingleton("ownedPostgres") as? TestDatabaseSettings
                ?: error("Use withPostgres for Spring Boot tests")
            database.verify(context.environment)
            factory.registerSingleton("verifiedPostgresSource", database.source)
        }
    }
}

/** Trust the actual fixture source, never a later source with the same name or values. */
internal class TestDatabaseSettings(
    private val properties: Map<String, String>,
    private val ownsRunningDatabase: () -> Boolean
) {
    val source = MapPropertySource("isolated-test", properties)

    fun verify(environment: ConfigurableEnvironment) {
        check(ownsRunningDatabase()) { "Missing proof of disposable PostgreSQL ownership" }
        check(properties.filterKeys { !it.startsWith("spring.flyway.") }.all { (key, expected) ->
            environment.getProperty(key) == expected
        }) { "Missing or changed PostgreSQL test configuration" }

        val defaults = V1Settings.defaults
        val sources = environment.propertySources.filterIsInstance<EnumerablePropertySource<*>>()
        check(V1Settings.hasInspectableSources(environment) && environment.propertySources[source.name] === source &&
            System.getProperties().stringPropertyNames().none(::isDatabaseKey) &&
            sources.all { candidate ->
                candidate === source || candidate.propertyNames.filter(::isDatabaseKey).all { key ->
                    V1Settings.isPackagedDefault(candidate, key)
                }
            } && (properties + defaults).all { (key, expected) -> environment.getProperty(key) == expected }
        ) { "Unexpected database configuration in isolated test" }
    }
}

private fun isDatabaseKey(name: String) = isPersistenceSetting(name.lowercase().filter(Char::isLetterOrDigit))

internal fun isPersistenceSetting(normalized: String) = listOf(
    "springdatasource", "springjpa", "springsqlinit", "hibernate", "jakartapersistence", "javaxpersistence",
    "hikaricp", "springmainlazyinitialization", "springdatajparepositoriesbootstrapmode",
    "springflyway", "flyway", "dbtargetid", "migrationusername", "migrationpassword", "postgrespassword",
    "dbusername", "dbpassword"
).any(normalized::startsWith)

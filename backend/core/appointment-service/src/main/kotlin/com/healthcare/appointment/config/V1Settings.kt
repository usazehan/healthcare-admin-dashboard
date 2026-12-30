package com.healthcare.appointment.config

import java.security.MessageDigest
import java.util.HexFormat
import org.springframework.beans.factory.config.BeanFactoryPostProcessor
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory
import org.springframework.boot.env.OriginTrackedMapPropertySource
import org.springframework.boot.env.RandomValuePropertySource
import org.springframework.boot.origin.TextResourceOrigin
import org.springframework.context.EnvironmentAware
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.Environment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.PropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Component

/** Runs even if an override disabled Flyway auto-configuration. No connection has been opened yet. */
@Component
internal class V1Settings : BeanFactoryPostProcessor, EnvironmentAware {
    private lateinit var environment: ConfigurableEnvironment

    override fun setEnvironment(environment: Environment) {
        this.environment = environment as ConfigurableEnvironment
    }

    val url get() = environment.getRequiredProperty("spring.datasource.url")
    val runtime get() = environment.getRequiredProperty("spring.datasource.username")
    val migrator get() = environment.getRequiredProperty("spring.flyway.user")
    val target get() = environment.getRequiredProperty("db.target.id")

    override fun postProcessBeanFactory(factory: ConfigurableListableBeanFactory) {
        try {
            check(factory.containsBeanDefinition("flywayInitializer"))
            val fixture = environment.propertySources["isolated-test"]
            check(fixture == null || fixture === factory.getSingleton("verifiedPostgresSource"))
            verifySources()
            val role = Regex("[a-z][a-z0-9_]{0,62}")
            check(role.matches(runtime) && role.matches(migrator) && runtime != migrator)
            check(runtime != "postgres" && migrator != "postgres")
            check(target.matches(Regex("[0-9a-f]{32}")))
            check(url == environment.getProperty("spring.flyway.url"))
            check(environment.getProperty("spring.datasource.password") != environment.getProperty("spring.flyway.password"))
            val resource = "db/migration/V1__appointments.sql"
            val reviewed = javaClass.classLoader.getResources(resource).toList().single()
            val hash = reviewed.openStream().use { MessageDigest.getInstance("SHA-256").digest(it.readBytes()) }
            check(HexFormat.of().formatHex(hash) == V1_SHA256)
        } catch (_: Exception) {
            error("V1 configuration rejected")
        }
    }

    private fun verifySources() {
        val sources = environment.propertySources
        val fixture = sources["isolated-test"]
        val approved = fixture ?: sources[StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME]!!
        // Only a programmatically injected, ownership-checked fixture can use a dynamic loopback port.
        if (fixture == null) {
            check(url == "jdbc:postgresql://db:5432/healthcare")
        } else {
            val local = Regex("jdbc:postgresql://127[.]0[.]0[.]1:([0-9]{1,5})/test_[a-f0-9]{32}")
            check(local.matchEntire(url)!!.groupValues[1].toInt() in 1..65535)
        }
        val inputs = setOf(
            "spring.datasource.url", "spring.datasource.username", "spring.datasource.password",
            "spring.flyway.url", "spring.flyway.user", "spring.flyway.password", "db.target.id"
        )
        fun sourceKey(key: String) = if (fixture == null) key.uppercase().replace('.', '_') else key
        val keys = inputs.map(::sourceKey).toSet()
        check(hasInspectableSources(environment))
        for (source in sources.filterIsInstance<EnumerablePropertySource<*>>()) {
            for (key in source.propertyNames) {
                val normalized = key.lowercase().filter(Char::isLetterOrDigit)
                if (prefixes.none(normalized::startsWith)) continue
                if (source === approved && key in keys) continue
                if (source === fixture && key in setOf("spring.jpa.hibernate.ddl-auto", "spring.sql.init.mode")) continue
                check(isPackagedDefault(source, key))
            }
        }
        check(defaults.all { (key, expected) -> environment.getProperty(key) == expected })
        check(inputs.all { key ->
            val value = approved.getProperty(sourceKey(key)) as? String
            return@all !value.isNullOrBlank() && environment.getProperty(key) == value
        })
    }

    companion object {
        private const val V1_SHA256 = "bd06a67ef06170acef98c9fa13c9ca35c57d5f553426d0439f728854dc5e654a"
        private val prefixes = listOf(
            "springdatasource", "springjpa", "springsqlinit", "hibernate", "jakartapersistence",
            "javaxpersistence", "hikaricp", "springmainlazyinitialization", "springdatajparepositoriesbootstrapmode",
            "springflyway", "flyway", "dbtargetid"
        )
        // Every setting must be inspectable. Only Boot's attached adapter, random values and
        // empty servlet placeholders are non-enumerable during a normal refresh.
        fun hasInspectableSources(environment: ConfigurableEnvironment) = environment.propertySources.all {
            it is EnumerablePropertySource<*> || it.javaClass == PropertySource.StubPropertySource::class.java ||
                it.javaClass == RandomValuePropertySource::class.java ||
                it.javaClass.name == "org.springframework.boot.context.properties.source.ConfigurationPropertySourcesPropertySource"
        }

        fun isPackagedDefault(source: PropertySource<*>, key: String): Boolean {
            if (source !is OriginTrackedMapPropertySource || key !in defaults) return false
            // Boot wraps the classpath resource with origin metadata. Compare the underlying URLs.
            val origin = source.getOrigin(key) as? TextResourceOrigin ?: return false
            return origin.resource.url.toExternalForm() == ClassPathResource("application.yml").url.toExternalForm() &&
                source.getProperty(key).toString() == defaults[key]
        }

        val defaults = mapOf(
            "spring.flyway.enabled" to "true",
            "spring.flyway.locations" to "classpath:db/migration",
            "spring.flyway.default-schema" to "public",
            "spring.flyway.create-schemas" to "false",
            "spring.flyway.baseline-on-migrate" to "false",
            "spring.flyway.clean-disabled" to "true",
            "spring.flyway.validate-on-migrate" to "true",
            "spring.flyway.lock-retry-count" to "3",
            "spring.flyway.postgresql.transactional-lock" to "false",
            "spring.datasource.hikari.connection-timeout" to "2000",
            "spring.datasource.hikari.validation-timeout" to "1000",
            "spring.datasource.hikari.minimum-idle" to "1",
            "spring.datasource.hikari.data-source-properties.connectTimeout" to "2",
            "spring.datasource.hikari.data-source-properties.socketTimeout" to "3",
            "spring.jpa.hibernate.ddl-auto" to "validate",
            "spring.sql.init.mode" to "never",
            "spring.jpa.open-in-view" to "false",
            "spring.jpa.show-sql" to "false"
        )
    }
}

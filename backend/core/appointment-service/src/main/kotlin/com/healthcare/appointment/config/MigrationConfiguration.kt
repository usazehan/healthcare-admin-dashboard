package com.healthcare.appointment.config

import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.SQLException
import java.util.Properties
import org.flywaydb.core.api.MigrationState
import org.flywaydb.core.internal.database.postgresql.PostgreSQLConfigurationExtension
import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.SimpleDriverDataSource

@Configuration(proxyBeanMethods = false)
internal class MigrationConfiguration {
    @Bean
    fun migrationConnection(settings: V1Settings) = FlywayConfigurationCustomizer { config ->
        // Boot 3.2 builds a separate SimpleDriverDataSource only with explicit Flyway settings.
        val jdbc = config.dataSource
        check(jdbc is SimpleDriverDataSource && jdbc.url == settings.url && jdbc.username == settings.migrator) {
            "V1 configuration rejected"
        }
        jdbc.connectionProperties = Properties().apply {
            setProperty("loginTimeout", "4")
            setProperty("connectTimeout", "2")
            setProperty("socketTimeout", "12")
            setProperty("options", "-c statement_timeout=8000 -c lock_timeout=3000")
        }
        // Verify each physical connection, including the one that will actually write history.
        config.dataSource(object : DelegatingDataSource(jdbc) {
            override fun getConnection(username: String, password: String): Connection =
                throw SQLException("V1 configuration rejected")

            override fun getConnection(): Connection {
                val connection = super.getConnection()
                try {
                    connection.verifyTarget(settings)
                    return connection
                } catch (_: Exception) {
                    connection.close()
                    throw SQLException("V1 target rejected", "3D000")
                }
            }
        })
    }

    @Bean
    fun migrateV1(settings: V1Settings, runtime: HikariDataSource) = FlywayMigrationStrategy { flyway ->
        val config = flyway.configuration
        val postgres = config.pluginRegister.getPlugin(PostgreSQLConfigurationExtension::class.java)
        check(!postgres.isTransactionalLock && config.isExecuteInTransaction &&
            runtime.jdbcUrl == settings.url && runtime.username == settings.runtime &&
            runtime.dataSource == null && runtime.dataSourceClassName == null && runtime.dataSourceJNDI == null &&
            runtime.connectionInitSql == null) { "V1 configuration rejected" }

        // Keep driver exceptions, SQL and credentials out of Spring's startup failure chain.
        var category = "V1 authentication failed"
        try {
            runtime.connection.use { connection ->
                check(connection.schema == "public" && connection.metaData.userName == settings.runtime)
            }
            config.dataSource.connection.use { connection ->
                category = "V1 schema rejected"
                connection.verifySchema(settings, allowEmpty = true)
            }
            category = "V1 migration failed"
            val v1 = flyway.info().all().single()
            check(v1.version.toString() == "1" && v1.script == "V1__appointments.sql" &&
                v1.state in setOf(MigrationState.PENDING, MigrationState.SUCCESS))
            flyway.migrate()
            flyway.validate()
            category = "V1 schema rejected"
            config.dataSource.connection.use { it.verifySchema(settings, allowEmpty = false) }
        } catch (failure: Exception) {
            if (failure is SQLException && failure.sqlState == "3D000") error("V1 target rejected")
            error(category)
        }
    }
}

private fun Connection.verifyTarget(settings: V1Settings) {
    verify(
        """SELECT current_setting('server_version_num')::int / 10000 = 15
              AND current_database() = ? AND current_schema = 'public'
              AND current_user = ? AND current_user = session_user
              AND (SELECT count(*) = 1 AND bool_and(target_id = ? AND runtime_user = ? AND migration_user = current_user)
                   FROM bootstrap.target)
              AND (SELECT relowner = 'postgres'::regrole AND relkind = 'r'
                   FROM pg_class WHERE oid = 'bootstrap.target'::regclass)
              AND (SELECT nspowner = 'postgres'::regrole FROM pg_namespace WHERE nspname = 'bootstrap')
              AND EXISTS (SELECT FROM pg_extension WHERE extname = 'btree_gist' AND extnamespace = 'bootstrap'::regnamespace)
              AND NOT has_table_privilege('bootstrap.target', 'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
              AND NOT has_schema_privilege('bootstrap', 'CREATE')
              AND (SELECT count(*) = 2 AND bool_and(rolcanlogin AND NOT (rolsuper OR rolcreaterole OR rolcreatedb
                       OR rolreplication OR rolbypassrls OR has_database_privilege(oid, current_database(), 'CREATE,TEMP')
                       OR EXISTS (SELECT FROM pg_auth_members WHERE member = pg_roles.oid))
                       AND has_schema_privilege(oid, 'public', 'CREATE') = (rolname = current_user))
                   FROM pg_roles WHERE rolname IN (current_user, ?))""",
        settings.url.substringAfterLast('/'), settings.migrator, settings.target, settings.runtime, settings.runtime
    )
}

/** Accept only a pristine schema, empty Flyway infrastructure after rollback, or a complete V1. */
private fun Connection.verifySchema(settings: V1Settings, allowEmpty: Boolean) {
    verify(
        """SELECT NOT EXISTS (SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace AND
                 (relowner <> current_user::regrole OR relname NOT IN
                    ('flyway_schema_history','flyway_schema_history_pk','flyway_schema_history_s_idx',
                     'appointments','appointments_pkey','appointments_id_seq')))
              AND NOT EXISTS (SELECT FROM pg_proc WHERE pronamespace = 'public'::regnamespace)
              AND NOT EXISTS (SELECT FROM pg_type WHERE typnamespace = 'public'::regnamespace AND
                  typname NOT IN ('appointments','_appointments','flyway_schema_history','_flyway_schema_history'))"""
    )
    val history = exists("SELECT to_regclass('public.flyway_schema_history') IS NOT NULL")
    if (history) {
        verify(
            """SELECT NOT has_table_privilege(runtime_user, 'flyway_schema_history',
                         'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
                  AND NOT has_any_column_privilege(runtime_user, 'flyway_schema_history', 'SELECT,INSERT,UPDATE,REFERENCES')
               FROM bootstrap.target"""
        )
    }
    if (!history || !exists("SELECT EXISTS (SELECT FROM public.flyway_schema_history)")) {
        check(allowEmpty)
        verify("SELECT NOT EXISTS (SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace AND relname LIKE 'appointments%')")
        return
    }
    verify(
        """SELECT count(*) = 1 AND bool_and(version = '1' AND script = 'V1__appointments.sql' AND success
                AND installed_by = current_user AND type = 'SQL' AND checksum IS NOT NULL)
           FROM public.flyway_schema_history"""
    )
    verify(
        """SELECT has_table_privilege(runtime_user, 'appointments', 'SELECT')
              AND has_table_privilege(runtime_user, 'appointments', 'INSERT')
              AND has_table_privilege(runtime_user, 'appointments', 'UPDATE')
              AND NOT has_table_privilege(runtime_user, 'appointments', 'DELETE,TRUNCATE,TRIGGER,REFERENCES')
              AND has_sequence_privilege(runtime_user, 'appointments_id_seq', 'USAGE')
              AND NOT has_sequence_privilege(runtime_user, 'appointments_id_seq', 'UPDATE,SELECT')
              AND NOT has_schema_privilege(runtime_user, 'bootstrap', 'USAGE,CREATE')
              AND pg_get_serial_sequence('public.appointments', 'id') = 'public.appointments_id_seq'
              AND (SELECT count(*) = 1 AND bool_and(contype = 'p' AND conkey = ARRAY[1]::smallint[])
                   FROM pg_constraint WHERE conrelid = 'public.appointments'::regclass)
           FROM bootstrap.target WHERE runtime_user = ?""", settings.runtime
    )
    // Hibernate also validates after Flyway. Check identity, nullability and shape before it can log a mismatch.
    verify(
        """SELECT array_agg(attname::text ORDER BY attnum) =
                ARRAY['id','patient_id','provider_id','start_time','end_time','status','type','notes','reason','created_at','updated_at']
              AND array_agg(format_type(atttypid, atttypmod) ORDER BY attnum) =
                ARRAY['bigint','character varying(255)','character varying(255)','timestamp(6) without time zone',
                      'timestamp(6) without time zone','smallint','smallint','text','text',
                      'timestamp(6) without time zone','timestamp(6) without time zone']
              AND bool_and(attnotnull = (attname NOT IN ('notes','reason')) AND (attidentity = 'd') = (attname = 'id'))
           FROM pg_attribute WHERE attrelid = 'appointments'::regclass AND attnum > 0 AND NOT attisdropped"""
    )
}

private fun Connection.verify(sql: String, vararg args: String) = check(exists(sql, *args))

private fun Connection.exists(sql: String, vararg args: String): Boolean =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { index, value -> statement.setString(index + 1, value) }
        statement.executeQuery().use { result -> result.next() && result.getBoolean(1) && !result.next() }
    }

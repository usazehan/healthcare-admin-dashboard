package com.healthcare.appointment

import com.healthcare.appointment.v1.AppointmentServiceGrpc
import com.healthcare.appointment.v1.AppointmentType
import com.healthcare.appointment.v1.CreateAppointmentRequest
import com.zaxxer.hikari.HikariDataSource
import io.grpc.ManagedChannelBuilder
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import org.flywaydb.core.Flyway
import org.flywaydb.core.internal.database.postgresql.PostgreSQLConfigurationExtension
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.datasource.SimpleDriverDataSource

@ExtendWith(OutputCaptureExtension::class)
class MigrationIntegrationTest {
    private val ports = mapOf("server.port" to 0, "grpc.server.port" to 0)

    @Test
    fun bootstrapAndV1UseSeparateRestrictedLogins(output: CapturedOutput) = againstPostgres(output) { admin ->
        admin.expect(
            """to_regclass('public.appointments') IS NULL AND to_regclass('public.flyway_schema_history') IS NULL
               AND EXISTS (SELECT FROM pg_extension WHERE extname = 'btree_gist')
               AND (SELECT relowner = 'postgres'::regrole FROM pg_class WHERE oid = 'bootstrap.target'::regclass)"""
        )
        val runtime = properties.getValue("spring.datasource.username")
        val migrator = properties.getValue("spring.flyway.user")
        application(ports).run().use { context ->
            val pool = context.getBean(HikariDataSource::class.java)
            val config = context.getBean(Flyway::class.java).configuration
            assertTrue(config.isCleanDisabled && !config.isBaselineOnMigrate && config.isValidateOnMigrate)
            assertTrue(config.isExecuteInTransaction && config.lockRetryCount == 3)
            assertFalse(config.pluginRegister.getPlugin(PostgreSQLConfigurationExtension::class.java).isTransactionalLock)
            assertTrue(config.dataSource !== pool)
            val driver = config.dataSource.unwrap(SimpleDriverDataSource::class.java).connectionProperties!!
            assertEquals("4", driver.getProperty("loginTimeout"))
            assertEquals("2", driver.getProperty("connectTimeout"))
            config.dataSource.connection.use { migration ->
                assertEquals(12000, migration.networkTimeout)
                migration.expect(
                    """current_user = '$migrator' AND current_schema = 'public'
                       AND current_setting('statement_timeout')::interval = interval '8 seconds'
                       AND current_setting('lock_timeout')::interval = interval '3 seconds'
                       AND NOT (SELECT rolsuper OR rolcreaterole OR rolcreatedb FROM pg_roles WHERE rolname=current_user)
                       AND NOT has_table_privilege('bootstrap.target', 'INSERT,UPDATE,DELETE,TRUNCATE')"""
                )
            }
            pool.connection.use { app ->
                assertEquals(3000, app.networkTimeout)
                app.expect(
                    """current_user = '$runtime' AND current_schema = 'public'
                       AND has_table_privilege('appointments', 'SELECT')
                       AND has_table_privilege('appointments', 'INSERT')
                       AND has_table_privilege('appointments', 'UPDATE')
                       AND NOT has_table_privilege('appointments', 'DELETE,TRUNCATE,REFERENCES,TRIGGER')
                       AND has_sequence_privilege('appointments_id_seq', 'USAGE')
                       AND NOT has_sequence_privilege('appointments_id_seq', 'SELECT,UPDATE')
                       AND NOT pg_has_role('$migrator', 'MEMBER')"""
                )
                for (sql in listOf(
                    "CREATE TABLE public.forbidden(i integer)", "CREATE TEMP TABLE forbidden(i integer)",
                    "ALTER TABLE appointments ADD forbidden integer", "SELECT * FROM flyway_schema_history",
                    "SELECT * FROM bootstrap.target", "SET ROLE $migrator", "SET ROLE postgres"
                )) {
                    val rejected = assertThrows(SQLException::class.java) { app.execute(sql) }
                    assertEquals("42501", rejected.sqlState)
                }
            }
            admin.expect(
                """(SELECT count(*) = 1 AND bool_and(version = '1' AND script = 'V1__appointments.sql'
                          AND installed_by = '$migrator' AND success AND checksum IS NOT NULL) FROM flyway_schema_history)
                   AND (SELECT count(*) = 3 AND bool_and(relowner = '$migrator'::regrole) FROM pg_class
                        WHERE oid IN ('appointments'::regclass, 'appointments_id_seq'::regclass,
                                      'flyway_schema_history'::regclass))"""
            )
            admin.expect(
                """(SELECT array_agg(attname::text ORDER BY attnum) =
                        ARRAY['id','patient_id','provider_id','start_time','end_time','status','type',
                              'notes','reason','created_at','updated_at']
                      AND array_agg(format_type(atttypid, atttypmod) ORDER BY attnum) =
                        ARRAY['bigint','character varying(255)','character varying(255)',
                              'timestamp(6) without time zone','timestamp(6) without time zone','smallint','smallint',
                              'text','text','timestamp(6) without time zone','timestamp(6) without time zone']
                      AND bool_and(attnotnull = (attname NOT IN ('notes','reason')))
                      AND bool_and((attidentity='d') = (attname='id'))
                    FROM pg_attribute WHERE attrelid='appointments'::regclass AND attnum > 0 AND NOT attisdropped)"""
            )
        }
    }

    @Test
    fun historyCommitFailureRollsBackAndRetries(output: CapturedOutput) = againstPostgres(output) { admin ->
        // A sequence survives rollback. Advance it only at commit, after proving that the table
        // and successful history tuple both belong to this transaction under Flyway's lock.
        admin.execute(
            """
            CREATE SEQUENCE bootstrap.history_attempt;
            CREATE FUNCTION bootstrap.fail_once() RETURNS trigger LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            BEGIN
                IF NOT EXISTS (SELECT FROM public.flyway_schema_history h JOIN pg_class c
                                 ON c.oid = 'public.appointments'::regclass
                               WHERE h.success AND h.version = '1' AND h.installed_by = session_user
                                 AND h.xmin = c.xmin AND h.xmin = pg_current_xact_id()::xid)
                   OR NOT EXISTS (SELECT FROM pg_locks WHERE pid=pg_backend_pid() AND locktype='advisory' AND granted)
                THEN RAISE EXCEPTION 'transaction proof missing'; END IF;
                IF nextval('bootstrap.history_attempt') = 1 THEN
                    RAISE EXCEPTION 'synthetic-exception /private/synthetic-path synthetic-record';
                END IF;
                RETURN NEW;
            END $$;
            CREATE FUNCTION bootstrap.instrument_ddl() RETURNS event_trigger LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            BEGIN
                IF to_regclass('public.appointments') IS NULL THEN
                    CREATE CONSTRAINT TRIGGER history_commit AFTER INSERT ON public.flyway_schema_history
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bootstrap.fail_once();
                ELSE
                    PERFORM pg_sleep(3.5);
                END IF;
            END $$;
            CREATE EVENT TRIGGER instrument_ddl ON ddl_command_end WHEN TAG IN ('CREATE TABLE')
                EXECUTE FUNCTION bootstrap.instrument_ddl();
            """
        )
        rejectStartup()
        admin.expect("(SELECT is_called AND last_value = 1 FROM bootstrap.history_attempt)")
        admin.expect("to_regclass('public.appointments') IS NULL AND to_regclass('public.appointments_id_seq') IS NULL")
        admin.expect("NOT EXISTS (SELECT FROM public.flyway_schema_history)")
        admin.expect("NOT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory')")
        application(ports).run().close()
        admin.createStatement().use { statement ->
            statement.executeQuery("SELECT execution_time FROM flyway_schema_history WHERE version = '1' AND success").use {
                assertTrue(it.next())
                val elapsed = it.getLong(1)
                assertTrue(elapsed > 3000)
                println("V1 retry after verified rollback completed in $elapsed ms")
            }
        }
        application(ports).run().close()
        admin.expect("(SELECT last_value = 2 FROM bootstrap.history_attempt)")
        admin.expect("(SELECT count(*) = 1 AND bool_and(success) FROM flyway_schema_history)")
    }

    @Test
    fun migrationAndHistoryLocksAreBounded(output: CapturedOutput) = againstPostgres(output) { admin ->
        // Capture Flyway's actual one-bigint advisory lock key during V1, independent of its hash algorithm.
        admin.execute(
            """
            CREATE SEQUENCE bootstrap.history_key;
            CREATE FUNCTION bootstrap.block_ddl() RETURNS event_trigger LANGUAGE plpgsql
                SECURITY DEFINER SET search_path = pg_catalog AS $$
            BEGIN
                IF to_regclass('public.appointments') IS NOT NULL THEN
                    PERFORM setval('bootstrap.history_key', (classid::bigint << 32) + objid::bigint)
                        FROM pg_locks WHERE locktype='advisory' AND granted AND pid=pg_backend_pid() AND objsubid=1;
                    PERFORM pg_advisory_xact_lock(701);
                END IF;
            END $$;
            CREATE EVENT TRIGGER block_ddl ON ddl_command_end WHEN TAG IN ('CREATE TABLE')
                EXECUTE FUNCTION bootstrap.block_ddl();
            SELECT pg_advisory_lock(701);
            """
        )
        val databaseWait = measureTimeMillis { rejectStartup() }
        assertTrue(databaseWait in 2700..15000, "Database lock outside startup budget")
        admin.expect("(SELECT is_called FROM bootstrap.history_key)")
        admin.expect("to_regclass('public.appointments') IS NULL AND NOT EXISTS (SELECT FROM flyway_schema_history)")
        admin.expect("pg_advisory_unlock(701)")
        admin.expect("(SELECT pg_try_advisory_lock(last_value) FROM bootstrap.history_key)")
        val historyWait = measureTimeMillis { rejectStartup() }
        assertTrue(historyWait in 2700..15000, "History lock outside startup budget")
        println("Blocked startups took ${databaseWait} ms for the database lock and ${historyWait} ms for the history lock")
        admin.expect("to_regclass('public.appointments') IS NULL AND NOT EXISTS (SELECT FROM flyway_schema_history)")
        admin.expect("(SELECT pg_advisory_unlock(last_value) FROM bootstrap.history_key)")
        application(ports).run().close()
    }

    @Test
    fun rejectsMissingTargetAndUnknownSchema(output: CapturedOutput) = againstPostgres(output) { admin ->
        admin.execute("ALTER TABLE bootstrap.target RENAME TO absent")
        rejectStartup()
        admin.expect("to_regclass('public.flyway_schema_history') IS NULL AND to_regclass('public.appointments') IS NULL")
        admin.execute("ALTER TABLE bootstrap.absent RENAME TO target; CREATE TABLE public.unrecognized(i int)")
        rejectStartup()
        admin.expect("to_regclass('public.flyway_schema_history') IS NULL AND to_regclass('public.appointments') IS NULL")
        admin.expect("to_regclass('public.unrecognized') IS NOT NULL")
    }

    @Test
    fun rejectsHistorySchemaAndPrivilegeDrift(output: CapturedOutput) = againstPostgres(output) { admin ->
        application(ports).run().close()
        admin.execute("UPDATE flyway_schema_history SET checksum = ~checksum")
        rejectStartup()
        admin.execute("UPDATE flyway_schema_history SET checksum = ~checksum, success=false")
        rejectStartup()
        admin.expect("NOT EXISTS (SELECT FROM flyway_schema_history WHERE success)")
        admin.execute(
            """UPDATE flyway_schema_history SET success=true;
               INSERT INTO flyway_schema_history (installed_rank,version,description,type,script,installed_by,success,execution_time)
               SELECT 2,'2','synthetic-record','SQL','synthetic-unrecognized',installed_by,true,1 FROM flyway_schema_history"""
        )
        rejectStartup()
        admin.expect("(SELECT count(*) = 2 FROM flyway_schema_history)")
        val runtime = properties.getValue("spring.datasource.username")
        admin.execute("DELETE FROM flyway_schema_history WHERE installed_rank=2; REVOKE INSERT ON appointments FROM $runtime")
        rejectStartup()
        admin.expect("NOT has_table_privilege('$runtime','appointments','INSERT')")
        admin.execute("GRANT INSERT ON appointments TO $runtime; ALTER TABLE appointments RENAME COLUMN notes TO unexpected")
        rejectStartup()
        admin.execute("ALTER TABLE appointments RENAME COLUMN unexpected TO notes")
        admin.execute("GRANT SELECT (checksum) ON flyway_schema_history TO $runtime")
        rejectStartup()
        admin.execute("REVOKE SELECT (checksum) ON flyway_schema_history FROM $runtime")
        admin.execute("ALTER TABLE appointments DROP CONSTRAINT appointments_pkey")
        rejectStartup()
        admin.execute("ALTER TABLE appointments ADD PRIMARY KEY (id)")
        application(ports).run().close()
        admin.execute("ALTER TABLE flyway_schema_history SET SCHEMA bootstrap")
        rejectStartup()
        admin.expect("to_regclass('public.flyway_schema_history') IS NULL AND to_regclass('public.appointments') IS NOT NULL")
    }

    @Test
    fun realRpcAndHealthFailuresKeepMarkersPrivate(output: CapturedOutput) = againstPostgres(output) { admin ->
        val runtime = properties.getValue("spring.datasource.username")
        application(ports).run().use { context ->
            admin.execute(
                """CREATE FUNCTION bootstrap.fail_write() RETURNS trigger LANGUAGE plpgsql AS $$
                   BEGIN
                       IF current_user <> '$runtime' THEN RAISE insufficient_privilege; END IF;
                       RAISE EXCEPTION 'synthetic-exception /private/synthetic-path %', NEW.notes;
                   END $$;
                   CREATE TRIGGER fail_write BEFORE INSERT ON appointments
                       FOR EACH ROW EXECUTE FUNCTION bootstrap.fail_write()"""
            )
            val channel = ManagedChannelBuilder.forAddress("127.0.0.1", context.getBean(Server::class.java).port)
                .usePlaintext().build()
            try {
                val request = CreateAppointmentRequest.newBuilder()
                    .setPatientId("synthetic-patient").setProviderId("synthetic-provider")
                    .setType(AppointmentType.APPOINTMENT_TYPE_CONSULTATION).setNotes("synthetic-record")
                    .setStartTime("2030-01-15T11:00:00-06:00").setEndTime("2030-01-15T11:20:00-06:00").build()
                val rejected = assertThrows(StatusRuntimeException::class.java) {
                    AppointmentServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, SECONDS).createAppointment(request)
                }
                assertEquals(Status.Code.INTERNAL, rejected.status.code)
                assertTrue(rejected.status.description == "Error creating appointment")
                assertTrue("sqlState=P0001" in output.all)
                admin.expect("NOT EXISTS (SELECT FROM appointments)")
            } finally {
                assertTrue(channel.shutdownNow().awaitTermination(5, SECONDS))
            }
            admin.execute("ALTER ROLE $runtime NOLOGIN")
            admin.expect(
                """(SELECT count(*) > 0 AND bool_and(pg_terminate_backend(pid, 3000))
                    FROM pg_stat_activity WHERE usename='$runtime')"""
            )
            val port = (context as ServletWebServerApplicationContext).webServer.port
            val health = URI("http://127.0.0.1:$port/health").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                health.connectTimeout = 2000
                health.readTimeout = 6000
                assertEquals(503, health.responseCode)
                assertTrue(health.errorStream.bufferedReader().use { it.readText() } == """{"status":"DOWN"}""")
            } finally {
                health.disconnect()
                admin.execute("ALTER ROLE $runtime LOGIN")
            }
        }
    }

    private fun againstPostgres(output: CapturedOutput, test: DisposablePostgres.(Connection) -> Unit) {
        withPostgres { database ->
            database.admin().use { admin -> database.test(admin) }
            val forbidden = listOf("synthetic-exception", "synthetic-path", "synthetic-patient", "synthetic-record",
                "jdbc:postgresql:", "org.postgresql.util.PSQLException", "insert into appointments (") +
                database.properties.filterKeys { it.endsWith("user") || it.endsWith("username") ||
                    it.endsWith("password") || it == "db.target.id" }.values
            val logs = output.all + database.logs()
            assertTrue(forbidden.none { logs.contains(it, ignoreCase = true) }, "Sensitive database diagnostics escaped")
        }
    }

    // Observe both requested loopback ports throughout refresh, including time spent blocked in PostgreSQL.
    private fun DisposablePostgres.rejectStartup() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val requested = ServerSocket(0, 1, loopback).use { http ->
            ServerSocket(0, 1, loopback).use { grpc -> mapOf("server.port" to http.localPort, "grpc.server.port" to grpc.localPort) }
        }
        val done = AtomicBoolean()
        val served = AtomicBoolean()
        val monitor = thread(name = "failed-startup-listeners", isDaemon = true) {
            while (!done.get()) {
                for (port in requested.values) {
                    try {
                        Socket().use { it.connect(InetSocketAddress(loopback, port), 100) }
                        served.set(true)
                    } catch (_: java.io.IOException) {
                        // Refused connections are expected until a successful startup.
                    }
                }
                Thread.sleep(10)
            }
        }
        try {
            val failure = assertThrows(Exception::class.java) { application(requested).run().close() }
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it.message?.contains("V1 ") == true },
                "Startup did not reach the V1 safeguard")
        } finally {
            done.set(true)
            monitor.join(2000)
        }
        assertFalse(monitor.isAlive || served.get(), "Failed startup exposed a listener")
    }

    private fun Connection.execute(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.expect(condition: String) {
        createStatement().use { statement ->
            statement.executeQuery("SELECT $condition").use { result ->
                assertTrue(result.next() && result.getBoolean(1) && !result.next(), "Unexpected PostgreSQL state")
            }
        }
    }
}

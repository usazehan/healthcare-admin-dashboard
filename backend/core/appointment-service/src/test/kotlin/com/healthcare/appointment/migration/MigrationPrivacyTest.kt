package com.healthcare.appointment.migration

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.healthcare.appointment.DisposablePostgres
import com.healthcare.appointment.grpc.AppointmentGrpcService
import com.healthcare.appointment.repository.AppointmentRepository
import com.healthcare.appointment.service.AppointmentService
import com.healthcare.appointment.v1.Appointment
import com.healthcare.appointment.v1.GetAppointmentRequest
import com.healthcare.appointment.withPostgres
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import org.flywaydb.core.api.FlywayException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension

@ExtendWith(OutputCaptureExtension::class)
class MigrationPrivacyTest {
    @Test
    fun restrictedFailuresStayPrivate(output: CapturedOutput) = withPostgres { database ->
        val markers = List(4) { "probe" + UUID.randomUUID().toString().replace("-", "") }
        val (migration, exclusion, invalid, missing) = markers
        try {
            // Exercise packaged logging and real V1, then stop Spring before attempting V2.
            database.application(mapOf("server.port" to 0, "grpc.server.port" to 0)).run().use {
                check(listOf("org.flywaydb", "org.postgresql", "com.zaxxer.hikari", "org.hibernate.engine.jdbc.spi")
                    .none { name -> LoggerFactory.getLogger(name).isErrorEnabled })
            }
            database.migrator().use { it.verifyLogging() }
            migrationFailure(database, migration)
            applyV2(database)
            database.runtime().use { runtime ->
                runtime.verifyLogging()
                runtime.createStatement().use { statement ->
                    check(statement.executeUpdate(booking(exclusion, "first", "'SCHEDULED'")) == 1)
                }
                runtime.probe(exclusion, "'CONFIRMED'", "23P01", "appointments_active_patient_excl")
                runtime.probe(invalid, "'UNKNOWN'", "23514", "appointments_status_check")
                runtime.probe(missing, "NULL", "23502", "status")
            }
        } catch (_: SQLException) {
            error("Unexpected database privacy probe failure")
        } catch (_: FlywayException) {
            error("Unexpected migration privacy probe failure")
        }

        val server = database.logs()
        check("PostgreSQL init process complete" in server) { "Missing database startup capture" }
        check("V2 migration probe SQLSTATE=P0001" in output.all) { "Missing test capture" }
        val forbidden = markers + database.properties.filterKeys {
            it.endsWith("user") || it.endsWith("username") || it.endsWith("password") || it == "db.target.id"
        }.values + listOf(
            "jdbc:postgresql:", "org.postgresql.util.PSQLException", "FlywaySqlScriptException", "Caused by:",
            "insert into appointments", "alter table public.appointments", "failing row contains",
            "conflicting key", "statement:", "P0001: ERROR"
        )
        for (stream in listOf(server, output.all)) {
            check(forbidden.none { stream.contains(it, ignoreCase = true) }) { "Sensitive diagnostic escaped" }
        }
        println("V2 privacy: startup and test controls present, four unique markers contained. " +
            "Both roles: log_min_messages=panic log_min_error_statement=panic log_statement=none " +
            "log_destination=stderr logging_collector=off. Server errors suppressed. RPC replies and logs sanitized.")
    }

    private fun Connection.verifyLogging() {
        createStatement().use { statement ->
            statement.executeQuery(
                """SELECT current_setting('log_min_messages') = 'panic'
                     AND current_setting('log_min_error_statement') = 'panic'
                     AND current_setting('log_statement') = 'none'
                     AND current_setting('log_destination') = 'stderr'
                     AND current_setting('logging_collector') = 'off'"""
            ).use { check(it.next() && it.getBoolean(1)) { "Unexpected PostgreSQL logging settings" } }
        }
    }

    private fun migrationFailure(database: DisposablePostgres, marker: String) {
        database.admin().use { admin ->
            admin.createStatement().use { statement ->
                statement.execute(
                    """CREATE FUNCTION bootstrap.privacy_fault() RETURNS event_trigger LANGUAGE plpgsql
                       SET search_path = pg_catalog AS $$
                       BEGIN
                           IF session_user = (SELECT migration_user FROM bootstrap.target)
                              AND EXISTS (SELECT FROM pg_event_trigger_ddl_commands()
                                          WHERE objid = 'public.appointments'::regclass) THEN
                               RAISE EXCEPTION USING ERRCODE='P0001', MESSAGE='$marker';
                           END IF;
                       END $$;
                       CREATE EVENT TRIGGER privacy_fault ON ddl_command_end WHEN TAG IN ('ALTER TABLE')
                           EXECUTE FUNCTION bootstrap.privacy_fault()"""
                )
                try {
                    applyV2(database)
                    error("Migration fault did not fire")
                } catch (failure: FlywayException) {
                    val actual = generateSequence<Throwable>(failure) { it.cause }
                        .filterIsInstance<PSQLException>().firstOrNull()
                    check(actual?.sqlState == "P0001" && actual.serverErrorMessage?.message == marker) {
                        "Wrong migration fault"
                    }
                    println("V2 migration probe SQLSTATE=P0001")
                }
                statement.execute("DROP EVENT TRIGGER privacy_fault; DROP FUNCTION bootstrap.privacy_fault()")
            }
        }
    }

    private fun booking(marker: String, provider: String, status: String) =
        """INSERT INTO appointments (patient_id, provider_id, start_time, end_time, status, type, created_at, updated_at)
           VALUES ('$marker', '$provider', '2030-01-15 10:00+00', '2030-01-15 10:20+00',
                   $status, 'CHECK_UP', '2029-01-01 00:00+00', '2029-01-01 00:00+00')"""

    private fun Connection.probe(marker: String, status: String, state: String, name: String) {
        try {
            createStatement().use { it.executeUpdate(booking(marker, "second", status)) }
            error("Expected $state")
        } catch (failure: PSQLException) {
            val server = checkNotNull(failure.serverErrorMessage)
            val actual = if (state == "23502") server.column else server.constraint
            check(failure.sqlState == state && actual == name && server.detail?.contains(marker) == true) {
                "Missing sensitive detail in the in-memory $state control"
            }
            verifyRpcBoundary(failure)
            println("V2 privacy probe SQLSTATE=$state client=INTERNAL cause=absent application=category-only")
        }
    }

    // Pass the actual driver failure through the existing diagnostic boundary without wiring a V2 application.
    private fun verifyRpcBoundary(failure: PSQLException) {
        val repository = Mockito.mock(AppointmentRepository::class.java)
        Mockito.`when`(repository.findById(1L)).thenThrow(IllegalStateException("storage failure", failure))
        val service = AppointmentGrpcService(AppointmentService(repository))
        val logger = LoggerFactory.getLogger(AppointmentGrpcService::class.java) as Logger
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        try {
            var rejected = false
            service.getAppointment(GetAppointmentRequest.newBuilder().setId("1").build(), object : StreamObserver<Appointment> {
                override fun onNext(value: Appointment) = error("Unexpected RPC response")
                override fun onCompleted() = error("Unexpected RPC success")
                override fun onError(t: Throwable) {
                    check(t is StatusRuntimeException && t.status.code == Status.Code.INTERNAL &&
                        t.status.description == "Error fetching appointment" && t.cause == null && t.trailers == null)
                    rejected = true
                }
            })
            val event = capture.list.single()
            check(rejected && event.throwableProxy == null && event.formattedMessage ==
                "Appointment RPC failed operation=GetAppointment exception=IllegalStateException sqlState=${failure.sqlState}")
        } finally {
            logger.detachAppender(capture)
            capture.stop()
        }
    }
}

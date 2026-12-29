package com.healthcare.appointment

import com.healthcare.appointment.client.MLService
import com.healthcare.appointment.v1.AppointmentServiceGrpc
import com.healthcare.appointment.v1.AppointmentStatus
import com.healthcare.appointment.v1.AppointmentType
import com.healthcare.appointment.v1.CancelAppointmentRequest
import com.healthcare.appointment.v1.CreateAppointmentRequest
import com.healthcare.appointment.v1.GetAppointmentRequest
import com.healthcare.appointment.v1.PredictNoShowRequest
import com.zaxxer.hikari.HikariDataSource
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Server
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.reflection.v1alpha.ServerReflectionGrpc
import io.grpc.reflection.v1alpha.ServerReflectionRequest
import io.grpc.reflection.v1alpha.ServerReflectionResponse
import io.grpc.stub.StreamObserver
import jakarta.persistence.EntityManagerFactory
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.JdbcTemplate

@ExtendWith(OutputCaptureExtension::class)
class ListenerIntegrationTest {
    private data class Ports(val http: Int = 0, val grpc: Int = 0)

    @Test
    fun listenersServeAndRebindWithoutOutboundRequests(output: CapturedOutput) {
        withTrap(output) { database, trap ->
            val first = exercise(database, trap, Ports())
            assertEquals(first, exercise(database, trap, first))
            for (port in listOf(first.http, first.grpc)) {
                ServerSocket().use { listener ->
                    listener.reuseAddress = true
                    listener.bind(InetSocketAddress("127.0.0.1", port))
                }
            }
        }
    }

    @Test
    fun restrictedRoleCanWriteAndCancelWithReflection(output: CapturedOutput) {
        withTrap(output) { database, trap ->
            exercise(database, trap, Ports()) { channel, jdbc, id ->
                val restricted = jdbc.queryForObject(
                    """SELECT current_user = ? AND NOT rolsuper AND NOT pg_has_role(current_user,'postgres','MEMBER')
                       AND NOT has_schema_privilege(current_user,'public','CREATE')
                       FROM pg_roles WHERE rolname = current_user""",
                    Boolean::class.java, database.properties.getValue("spring.datasource.username")
                )
                assertTrue(restricted == true)
                checkReflection(channel)
                val cancelled = AppointmentServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, SECONDS)
                    .cancelAppointment(CancelAppointmentRequest.newBuilder().setId(id).build())
                assertEquals(AppointmentStatus.APPOINTMENT_STATUS_CANCELLED, cancelled.status)
                val stored = jdbc.queryForObject("SELECT status FROM appointments WHERE id = ?", Int::class.java, id.toLong())
                assertEquals(com.healthcare.appointment.model.AppointmentStatus.CANCELLED.ordinal, stored)
            }
        }
    }

    private fun checkReflection(channel: ManagedChannel) {
        val result = CompletableFuture<ServerReflectionResponse>()
        val requests = ServerReflectionGrpc.newStub(channel).withDeadlineAfter(5, SECONDS)
            .serverReflectionInfo(object : StreamObserver<ServerReflectionResponse> {
                override fun onNext(response: ServerReflectionResponse) { result.complete(response) }
                override fun onError(error: Throwable) { result.completeExceptionally(error) }
                override fun onCompleted() = Unit
            })
        requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build())
        requests.onCompleted()
        val services = result.get(6, SECONDS).listServicesResponse.serviceList
        assertTrue(services.any { it.name == AppointmentServiceGrpc.SERVICE_NAME })
    }

    private fun withTrap(output: CapturedOutput, test: (DisposablePostgres, Int) -> Unit) {
        withPostgres { database ->
            val trap = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val attempted = FutureTask {
                try {
                    trap.accept().use { true }
                } catch (failure: SocketException) {
                    if (!trap.isClosed) throw failure
                    false
                }
            }
            trap.use {
                thread(name = "outbound-probe", isDaemon = true) { attempted.run() }
                test(database, trap.localPort)
            }
            assertFalse(attempted.get(3, SECONDS), "Unexpected outbound ML, analytics or registry connection")
            val sensitive = listOf("jdbc:postgresql:", "synthetic-note", "synthetic-patient") +
                database.properties.getValue("spring.datasource.password") +
                database.properties.getValue("spring.datasource.username")
            assertTrue(sensitive.none { it in output.all }, "Application output contained sensitive data")
        }
    }

    private fun exercise(
        database: DisposablePostgres,
        trap: Int,
        requested: Ports,
        afterCreate: (ManagedChannel, JdbcTemplate, String) -> Unit = { _, _, _ -> }
    ): Ports {
        val settings = mapOf<String, Any>(
            "server.address" to "127.0.0.1",
            "server.port" to requested.http,
            "grpc.server.address" to "127.0.0.1",
            "grpc.server.port" to requested.grpc,
            "ml.service.url" to "127.0.0.1",
            "ml.service.port" to trap,
            "analytics.url" to "http://127.0.0.1:$trap",
            "mlflow.tracking.uri" to "http://127.0.0.1:$trap",
            "mlflow.registry.uri" to "http://127.0.0.1:$trap"
        )
        val application = database.application(settings)
        lateinit var grpc: Server
        lateinit var pool: HikariDataSource
        val bound = application.run().use { context ->
            grpc = context.getBean(Server::class.java)
            pool = context.getBean(HikariDataSource::class.java)
            assertTrue(context.getBeansOfType(MLService::class.java).isEmpty())
            assertTrue(context.getBeansOfType(ManagedChannel::class.java).isEmpty())
            val ports = Ports((context as ServletWebServerApplicationContext).webServer.port, grpc.port)
            assertTrue(ports.http > 0 && ports.grpc > 0)
            checkHealth(ports.http)
            val emf = context.getBean(EntityManagerFactory::class.java)
            assertEquals("validate", emf.properties["hibernate.hbm2ddl.auto"])
            checkAppointments(ports.grpc) { channel, id -> afterCreate(channel, JdbcTemplate(pool), id) }
            ports
        }
        assertTrue(grpc.isTerminated, "gRPC listener still running after context close")
        assertTrue(pool.isClosed, "Database pool still running after context close")
        return bound
    }

    private fun checkHealth(port: Int) {
        val url = URI.create("http://127.0.0.1:$port/health").toURL()
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = 3000
            connection.readTimeout = 5000
            connection.instanceFollowRedirects = false
            assertEquals(200, connection.responseCode)
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            assertTrue(body == """{"status":"UP"}""", "Unexpected health response")
        } finally {
            connection.disconnect()
        }
    }

    private fun checkAppointments(port: Int, afterCreate: (ManagedChannel, String) -> Unit) {
        val channel = ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build()
        try {
            fun client() = AppointmentServiceGrpc.newBlockingStub(channel).withDeadlineAfter(5, SECONDS)
            fun lookup(id: String) = GetAppointmentRequest.newBuilder().setId(id).build()
            val missing = assertThrows(StatusRuntimeException::class.java) {
                client().getAppointment(lookup(Long.MAX_VALUE.toString()))
            }
            assertEquals(Status.Code.NOT_FOUND, missing.status.code)
            val request = CreateAppointmentRequest.newBuilder()
                .setPatientId("synthetic-patient")
                .setProviderId("synthetic-provider")
                .setStartTime("2030-01-15T11:00:00-06:00")
                .setEndTime("2030-01-15T11:20:00-06:00")
                .setType(AppointmentType.APPOINTMENT_TYPE_CONSULTATION)
                .setNotes("synthetic-note")
                .build()
            val id = client().createAppointment(request).id
            assertTrue(id.toLong() > 0)
            val fetched = client().getAppointment(lookup(id))
            assertEquals(id, fetched.id)
            assertTrue(fetched.patientId == request.patientId && fetched.providerId == request.providerId)
            val disabled = assertThrows(StatusRuntimeException::class.java) {
                client().predictNoShow(PredictNoShowRequest.newBuilder().setAppointmentId(id).build())
            }
            assertEquals(Status.Code.UNAVAILABLE, disabled.status.code)
            afterCreate(channel, id)
        } finally {
            assertTrue(channel.shutdownNow().awaitTermination(5, SECONDS), "Test channel did not terminate")
        }
    }
}

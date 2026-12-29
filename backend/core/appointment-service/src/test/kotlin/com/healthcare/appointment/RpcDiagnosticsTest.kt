package com.healthcare.appointment

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.healthcare.appointment.grpc.AppointmentGrpcService
import com.healthcare.appointment.repository.AppointmentRepository
import com.healthcare.appointment.service.AppointmentService
import com.healthcare.appointment.v1.Appointment
import com.healthcare.appointment.v1.GetAppointmentRequest
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.StreamObserver
import java.sql.SQLException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.slf4j.LoggerFactory

class RpcDiagnosticsTest {
    @Test
    fun unexpectedRpcFailureLogsSafeDiagnostics() {
        verifyFailure("08006", "08006")
    }

    @Test
    fun invalidSqlStateIsNotLogged() {
        verifyFailure("08006\nprivate-marker", "unavailable")
    }

    private fun verifyFailure(sqlState: String, expectedState: String) {
        val repository = Mockito.mock(AppointmentRepository::class.java)
        val id = 98405071L
        val cause = SQLException("jdbc:postgresql://synthetic.invalid/test password=private-marker", sqlState)
        Mockito.`when`(repository.findById(id))
            .thenThrow(IllegalStateException("synthetic-note appointment=$id", cause))
        val service = AppointmentGrpcService(AppointmentService(repository))
        val request = GetAppointmentRequest.newBuilder().setId(id.toString()).build()
        val observer = object : StreamObserver<Appointment> {
            override fun onNext(value: Appointment) = error("Unexpected response")
            override fun onCompleted() = error("Unexpected completion")
            override fun onError(t: Throwable) = throw t
        }

        val logger = LoggerFactory.getLogger(AppointmentGrpcService::class.java) as Logger
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        try {
            val error = assertThrows(StatusRuntimeException::class.java) {
                service.getAppointment(request, observer)
            }
            assertEquals(Status.Code.INTERNAL, error.status.code)
            assertEquals("Error fetching appointment", error.status.description)
            assertNull(error.cause)
            val event = capture.list.single()
            assertEquals(
                "Appointment RPC failed operation=GetAppointment exception=IllegalStateException sqlState=$expectedState",
                event.formattedMessage
            )
            assertNull(event.throwableProxy)
        } finally {
            logger.detachAppender(capture)
            capture.stop()
        }
    }
}

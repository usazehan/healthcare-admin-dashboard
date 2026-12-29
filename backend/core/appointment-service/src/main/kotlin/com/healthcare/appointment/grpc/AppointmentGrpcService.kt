package com.healthcare.appointment.grpc

import com.healthcare.appointment.model.Appointment
import com.healthcare.appointment.model.AppointmentStatus
import com.healthcare.appointment.service.AppointmentService
import com.healthcare.appointment.util.DEFAULT_PAGE_SIZE
import com.healthcare.appointment.util.PaginationUtils
import com.healthcare.appointment.v1.*
import com.healthcare.appointment.v1.Appointment as ProtoAppointment
import com.healthcare.appointment.v1.AppointmentServiceGrpc
import com.healthcare.common.v1.PaginationResponse
import io.grpc.Status
import io.grpc.stub.StreamObserver
import java.sql.SQLException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * gRPC service implementation for appointment management. Handles appointment creation and other
 * appointment-related operations.
 */
@Service
class AppointmentGrpcService(
    private val appointmentService: AppointmentService
) : AppointmentServiceGrpc.AppointmentServiceImplBase() {
    private val log = LoggerFactory.getLogger(javaClass)
    private val sqlStatePattern = Regex("[0-9A-Z]{5}")

    private fun StreamObserver<*>.internalError(operation: String, description: String, failure: Exception) {
        // Bound the cause walk and never pass a throwable or its message to the logger.
        val sqlState = generateSequence<Throwable>(failure) { it.cause }
            .take(10)
            .filterIsInstance<SQLException>()
            .mapNotNull { it.sqlState }
            .firstOrNull { sqlStatePattern.matches(it) }
        log.error(
            "Appointment RPC failed operation={} exception={} sqlState={}",
            operation, failure.javaClass.simpleName, sqlState ?: "unavailable"
        )
        onError(Status.INTERNAL.withDescription(description).asRuntimeException())
    }

    /** Creates a new appointment based on the provided request. */
    override fun createAppointment(
            request: CreateAppointmentRequest,
            responseObserver: StreamObserver<ProtoAppointment>
    ) {
        try {
            val formatter = DateTimeFormatter.ISO_DATE_TIME
            val start = LocalDateTime.parse(request.startTime, formatter)
            val end = LocalDateTime.parse(request.endTime, formatter)
            val domainAppointment =
                    Appointment(
                            patientId = request.patientId,
                            providerId = request.providerId,
                            startTime = start,
                            endTime = end,
                            type = request.type.toDomain(),
                            notes = request.notes,
                            reason = request.reason,
                            status = AppointmentStatus.SCHEDULED,
                            createdAt = LocalDateTime.now(),
                            updatedAt = LocalDateTime.now(),
                    )

            val result = runBlocking { appointmentService.createAppointment(domainAppointment) }
            responseObserver.onNext(result.toProto())
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("CreateAppointment", "Error creating appointment", failure)
        }
    }

    override fun getAppointment(
            request: GetAppointmentRequest,
            responseObserver: StreamObserver<ProtoAppointment>
    ) {
        try {
            val appointment = appointmentService.getAppointment(request.id.toLong())

            if (appointment == null) {
                responseObserver.onError(
                        Status.NOT_FOUND
                                .withDescription("Appointment not found")
                                .asRuntimeException()
                )
                return
            }

            responseObserver.onNext(appointment.toProto())
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("GetAppointment", "Error fetching appointment", failure)
        }
    }

    override fun listAppointments(
            request: ListAppointmentsRequest,
            responseObserver: StreamObserver<ListAppointmentsResponse>
    ) {
        try {
            // 1) Parse dates
            val start =
                    LocalDateTime.parse(
                            request.dateRange.startDate,
                            DateTimeFormatter.ISO_DATE_TIME
                    )
            val end =
                    LocalDateTime.parse(request.dateRange.endDate, DateTimeFormatter.ISO_DATE_TIME)

            // 2) Parse pageToken/pageSize
            val pageSize = request.pagination.pageSize.takeIf { it > 0 } ?: DEFAULT_PAGE_SIZE
            val pageIndex = PaginationUtils.decodePageToken(request.pagination.pageToken)

            // 3) Delegate to domain service
            val page = appointmentService.listAppointmentsInRange(start, end, pageIndex, pageSize)

            // 4) Build PaginationResponse
            val paginationProto =
                    PaginationResponse.newBuilder()
                            .setTotalCount(page.totalElements.toInt())
                            .setNextPageToken(PaginationUtils.encodePageToken(pageIndex + 1))
                            .setHasMore(page.hasNext())
                            .build()

            // 5) Map domain → proto and return
            val response =
                    ListAppointmentsResponse.newBuilder()
                            .addAllAppointments(page.content.map { it.toProto() })
                            .setPagination(paginationProto)
                            .build()

            responseObserver.onNext(response)
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("ListAppointments", "Error listing appointments", failure)
        }
    }

    override fun updateAppointment(
            request: UpdateAppointmentRequest,
            responseObserver: StreamObserver<ProtoAppointment>
    ) {
        try {
            val existingAppointment = appointmentService.getAppointment(request.id.toLong())

            if (existingAppointment == null) {
                responseObserver.onError(
                        Status.NOT_FOUND
                                .withDescription("Appointment not found")
                                .asRuntimeException()
                )
                return
            }

            val updatedAppointment =
                    existingAppointment.copy(
                            startTime =
                                    LocalDateTime.parse(
                                            request.startTime,
                                            DateTimeFormatter.ISO_DATE_TIME
                                    ),
                            endTime =
                                    LocalDateTime.parse(
                                            request.endTime,
                                            DateTimeFormatter.ISO_DATE_TIME
                                    ),
                            type = request.type.toDomain(),
                            notes = request.notes,
                            reason = request.reason,
                            status = AppointmentStatus.SCHEDULED,
                            updatedAt = LocalDateTime.now(),
                    )

            val result = runBlocking { appointmentService.createAppointment(updatedAppointment) }
            responseObserver.onNext(result.toProto())
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("UpdateAppointment", "Error updating appointment", failure)
        }
    }

    override fun cancelAppointment(
            request: CancelAppointmentRequest,
            responseObserver: StreamObserver<ProtoAppointment>
    ) {
        try {
            val appointment = appointmentService.getAppointment(request.id.toLong())

            if (appointment == null) {
                responseObserver.onError(
                        Status.NOT_FOUND
                                .withDescription("Appointment not found")
                                .asRuntimeException()
                )
                return
            }

            val updatedAppointment =
                    appointmentService.updateAppointmentStatus(
                            id = appointment.id,
                            status = AppointmentStatus.CANCELLED
                    )

            if (updatedAppointment == null) {
                responseObserver.onError(
                        Status.INTERNAL
                                .withDescription("Failed to cancel appointment")
                                .asRuntimeException()
                )
                return
            }

            responseObserver.onNext(updatedAppointment.toProto())
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("CancelAppointment", "Error cancelling appointment", failure)
        }
    }

    override fun changeAppointmentStatus(
            request: ChangeAppointmentStatusRequest,
            responseObserver: StreamObserver<ProtoAppointment>
    ) {
        try {
            val appointment = appointmentService.getAppointment(request.id.toLong())

            if (appointment == null) {
                responseObserver.onError(
                        Status.NOT_FOUND
                                .withDescription("Appointment not found")
                                .asRuntimeException()
                )
                return
            }

            val updatedAppointment =
                    appointmentService.updateAppointmentStatus(
                            id = appointment.id,
                            status = request.status.toDomain()
                    )

            if (updatedAppointment == null) {
                responseObserver.onError(
                        Status.INTERNAL
                                .withDescription("Failed to change appointment status")
                                .asRuntimeException()
                )
                return
            }

            responseObserver.onNext(updatedAppointment.toProto())
            responseObserver.onCompleted()
        } catch (failure: Exception) {
            responseObserver.internalError("ChangeAppointmentStatus", "Error changing appointment status", failure)
        }
    }

    override fun predictNoShow(
        request: PredictNoShowRequest,
        responseObserver: StreamObserver<PredictNoShowResponse>
    ) {
        responseObserver.onError(
            Status.UNAVAILABLE.withDescription("Prediction is disabled").asRuntimeException()
        )
    }
}

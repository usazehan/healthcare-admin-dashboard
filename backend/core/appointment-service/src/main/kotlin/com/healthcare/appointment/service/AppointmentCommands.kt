package com.healthcare.appointment.service

import com.healthcare.appointment.model.AppointmentStatus
import com.healthcare.appointment.model.AppointmentType
import java.time.Instant

/** Submitted values, before validation. Type and status use the short domain names. */
internal data class VisitFields(
    val startTime: String?,
    val endTime: String?,
    val type: String?,
    val reason: String? = null,
    val notes: String? = null
) {
    override fun toString() = "VisitFields"
}

internal data class CreateAppointment(
    val patientId: String?,
    val providerId: String?,
    val visit: VisitFields,
    val resourceId: String? = null
) {
    override fun toString() = "CreateAppointment"
}

internal sealed class AppointmentMutation {
    abstract val id: String?
    abstract val expectedVersion: Long?

    final override fun toString(): String = javaClass.simpleName
}

/**
 * Full replacement. HTTP must check presence of both text keys before constructing this
 * command. Plain proto3 strings default to empty. Neither input can reassign the parties.
 */
internal data class EditAppointment(
    override val id: String?,
    override val expectedVersion: Long?,
    val visit: VisitFields
) : AppointmentMutation()

internal data class CancelAppointment(
    override val id: String?,
    override val expectedVersion: Long?,
    val cancellationReason: String?
) : AppointmentMutation()

internal data class ChangeStatus(
    override val id: String?,
    override val expectedVersion: Long?,
    val status: String?
) : AppointmentMutation()

/** Only a creation proposal has no ID. Assignment belongs to persistence. */
internal data class AppointmentState(
    val id: Long?,
    val patientId: String,
    val providerId: String,
    val startTime: Instant,
    val endTime: Instant,
    val type: AppointmentType,
    val reason: String,
    val notes: String,
    val status: AppointmentStatus,
    val cancellationReason: String,
    val version: Long,
    val createdAt: Instant,
    val updatedAt: Instant
) {
    override fun toString() = "AppointmentState"
}

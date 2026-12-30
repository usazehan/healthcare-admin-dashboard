package com.healthcare.appointment.service

import com.healthcare.appointment.model.AppointmentStatus
import com.healthcare.appointment.service.AppointmentFailure.Invalid
import com.healthcare.appointment.service.AppointmentFailure.InvalidTransition
import com.healthcare.appointment.validation.AppointmentCommandValidator
import com.healthcare.appointment.validation.AppointmentTime
import com.healthcare.appointment.validation.ValidVisit
import java.time.Clock
import java.time.Instant

private const val MAX_VERSION = 9_007_199_254_740_991L

/** Proposals only. A caller must supply the authoritative scoped state after any lock wait. */
internal class AppointmentRules(private val clock: Clock) {
    fun create(command: CreateAppointment): AppointmentDecision {
        val patient = command.patientId?.takeIf(AppointmentCommandValidator::isReference)
            ?: return Invalid(AppointmentField.PATIENT_ID)
        val provider = command.providerId?.takeIf(AppointmentCommandValidator::isReference)
            ?: return Invalid(AppointmentField.PROVIDER_ID)
        if (!command.resourceId.isNullOrEmpty()) return Invalid(AppointmentField.RESOURCE_ID)

        return AppointmentCommandValidator.visit(command.visit) { visit ->
            val now = AppointmentTime.sample(clock) ?: return@visit AppointmentFailure.Internal
            if (visit.start <= now) return@visit Invalid(AppointmentField.START_TIME)
            Proposed(
                AppointmentState(
                    id = null,
                    patientId = patient,
                    providerId = provider,
                    startTime = visit.start,
                    endTime = visit.end,
                    type = visit.type,
                    reason = visit.reason,
                    notes = visit.notes,
                    status = AppointmentStatus.SCHEDULED,
                    cancellationReason = "",
                    version = 1,
                    createdAt = now,
                    updatedAt = now
                )
            )
        }
    }

    fun mutate(command: AppointmentMutation, current: AppointmentState?): AppointmentDecision {
        val id = AppointmentCommandValidator.appointmentId(command.id) ?: return Invalid(AppointmentField.ID)
        val expected = command.expectedVersion?.takeIf { it in 1..MAX_VERSION }
            ?: return Invalid(AppointmentField.EXPECTED_VERSION)

        fun decide(change: Change): AppointmentDecision {
            if (current == null || current.id != id) return AppointmentFailure.Missing
            if (current.version != expected) return AppointmentFailure.StaleVersion
            val now = AppointmentTime.sample(clock) ?: return AppointmentFailure.Internal
            return transition(current, change, now)
        }

        // Complete intrinsic validation even when the scoped lookup found no appointment.
        return when (command) {
            is EditAppointment -> AppointmentCommandValidator.visit(command.visit) { decide(Edit(it)) }
            is CancelAppointment -> {
                val reason = AppointmentCommandValidator.cancellation(command.cancellationReason)
                    ?: return Invalid(AppointmentField.CANCELLATION_REASON)
                decide(Cancel(reason))
            }
            is ChangeStatus -> when (command.status) {
                "CONFIRMED" -> decide(Confirm)
                "COMPLETED" -> decide(Outcome(AppointmentStatus.COMPLETED))
                "NO_SHOW" -> decide(Outcome(AppointmentStatus.NO_SHOW))
                else -> Invalid(AppointmentField.STATUS)
            }
        }
    }

    private sealed interface Change
    private class Edit(val visit: ValidVisit) : Change
    private class Cancel(val reason: String) : Change
    private data object Confirm : Change
    private class Outcome(val status: AppointmentStatus) : Change

    private fun transition(current: AppointmentState, change: Change, now: Instant): AppointmentDecision {
        val scheduled = current.status == AppointmentStatus.SCHEDULED
        if (!scheduled && current.status != AppointmentStatus.CONFIRMED) return InvalidTransition
        val next = when (change) {
            Confirm -> {
                if (!scheduled || now >= current.startTime) return InvalidTransition
                current.copy(status = AppointmentStatus.CONFIRMED)
            }
            is Cancel -> {
                if (now >= current.startTime) return InvalidTransition
                current.copy(status = AppointmentStatus.CANCELLED, cancellationReason = change.reason)
            }
            is Edit -> {
                if (now >= current.startTime) return InvalidTransition
                val visit = change.visit
                if (visit.start <= now) return Invalid(AppointmentField.START_TIME)
                current.copy(
                    startTime = visit.start,
                    endTime = visit.end,
                    type = visit.type,
                    reason = visit.reason,
                    notes = visit.notes
                )
            }
            is Outcome -> {
                if (now < current.endTime) return InvalidTransition
                current.copy(status = change.status)
            }
        }
        if (current.version == MAX_VERSION) return AppointmentFailure.VersionExhausted
        return Proposed(next.copy(version = current.version + 1, updatedAt = now))
    }
}

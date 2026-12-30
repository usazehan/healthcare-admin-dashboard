package com.healthcare.appointment

import com.healthcare.appointment.model.AppointmentStatus
import com.healthcare.appointment.model.AppointmentStatus.CANCELLED
import com.healthcare.appointment.model.AppointmentStatus.COMPLETED
import com.healthcare.appointment.model.AppointmentStatus.CONFIRMED
import com.healthcare.appointment.model.AppointmentStatus.NO_SHOW
import com.healthcare.appointment.model.AppointmentStatus.SCHEDULED
import com.healthcare.appointment.model.AppointmentType.APPOINTMENT_TYPE_CONSULTATION
import com.healthcare.appointment.model.AppointmentType.APPOINTMENT_TYPE_FOLLOW_UP
import com.healthcare.appointment.service.AppointmentDecision
import com.healthcare.appointment.service.AppointmentFailure
import com.healthcare.appointment.service.AppointmentFailure.Invalid
import com.healthcare.appointment.service.AppointmentFailure.InvalidTransition
import com.healthcare.appointment.service.AppointmentFailure.Missing
import com.healthcare.appointment.service.AppointmentFailure.StaleVersion
import com.healthcare.appointment.service.AppointmentFailure.VersionExhausted
import com.healthcare.appointment.service.AppointmentField
import com.healthcare.appointment.service.AppointmentMutation
import com.healthcare.appointment.service.AppointmentRules
import com.healthcare.appointment.service.AppointmentState
import com.healthcare.appointment.service.CancelAppointment
import com.healthcare.appointment.service.ChangeStatus
import com.healthcare.appointment.service.CreateAppointment
import com.healthcare.appointment.service.EditAppointment
import com.healthcare.appointment.service.Proposed
import com.healthcare.appointment.service.VisitFields
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.MICROS
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class AppointmentLifecycleTest {
    enum class Action { CONFIRM, EDIT, CANCEL, COMPLETE, NO_SHOW }
    enum class Moment { BEFORE_START, AT_START, INSIDE, AT_END, AFTER_END }

    companion object {
        private const val MAX_VERSION = 9_007_199_254_740_991L

        @JvmStatic
        fun matrixCases() = listOf(SCHEDULED, CONFIRMED, COMPLETED, CANCELLED, NO_SHOW).flatMap { status ->
            Action.values().flatMap { action ->
                Moment.values().map { moment -> Arguments.of(status, action, moment) }
            }
        }

        // Independent acceptance table. Every unlisted row rejects all actions.
        private val allowed = mapOf(
            (SCHEDULED to Moment.BEFORE_START) to setOf(Action.CONFIRM, Action.EDIT, Action.CANCEL),
            (CONFIRMED to Moment.BEFORE_START) to setOf(Action.EDIT, Action.CANCEL),
            (SCHEDULED to Moment.AT_END) to setOf(Action.COMPLETE, Action.NO_SHOW),
            (SCHEDULED to Moment.AFTER_END) to setOf(Action.COMPLETE, Action.NO_SHOW),
            (CONFIRMED to Moment.AT_END) to setOf(Action.COMPLETE, Action.NO_SHOW),
            (CONFIRMED to Moment.AFTER_END) to setOf(Action.COMPLETE, Action.NO_SHOW)
        )
    }

    private val now = Instant.parse("2030-01-15T16:00:00Z")
    private val original = AppointmentState(
        id = 37,
        patientId = "Synthetic-A",
        providerId = "Synthetic-B",
        startTime = Instant.parse("2030-01-15T17:00:00Z"),
        endTime = Instant.parse("2030-01-15T17:20:00Z"),
        type = APPOINTMENT_TYPE_CONSULTATION,
        reason = "  Original visit  ",
        notes = "  Original notes  ",
        status = SCHEDULED,
        cancellationReason = "",
        version = 4,
        createdAt = now.minusSeconds(120),
        updatedAt = now.minusSeconds(60)
    )
    private val id = original.id.toString()
    private val unchanged = VisitFields(
        original.startTime.toString(), original.endTime.toString(), "CONSULTATION", original.reason, original.notes
    )
    private val replacement = VisitFields(
        "2030-01-15T18:00:00Z", "2030-01-15T18:40:00Z", "FOLLOW_UP", " New visit ", " New notes "
    )

    @ParameterizedTest(name = "matrix {0} {1} {2}")
    @MethodSource("matrixCases")
    fun matrix(status: AppointmentStatus, action: Action, moment: Moment) {
        val current = original.copy(
            status = status,
            cancellationReason = if (status == CANCELLED) "Prior change" else ""
        )
        val at = when (moment) {
            Moment.BEFORE_START -> current.startTime.minus(1, MICROS)
            Moment.AT_START -> current.startTime
            Moment.INSIDE -> current.startTime.plusSeconds(600)
            Moment.AT_END -> current.endTime
            Moment.AFTER_END -> current.endTime.plus(1, MICROS)
        }
        val result = mutate(command(action, current.version), current, at)
        if (action in allowed[status to moment].orEmpty()) {
            assertTrue(result.proposal() == expected(action, current, at), "Unexpected proposed state")
        } else {
            result.rejects(InvalidTransition)
        }
    }

    @Test
    fun bookingConfirmationAndReschedule() {
        val visit = unchanged.copy(startTime = "2030-01-15T11:00:00-06:00", endTime = "2030-01-15T11:20:00-06:00")
        val created = rulesAt(now).create(CreateAppointment(original.patientId, original.providerId, visit)).proposal()
        assertTrue(created == original.copy(id = null, version = 1, createdAt = now, updatedAt = now))
        val assigned = created.copy(id = original.id)
        val confirmed = mutate(ChangeStatus(id, 1, "CONFIRMED"), assigned).proposal()
        assertTrue(confirmed == assigned.copy(status = CONFIRMED, version = 2))
        val moved = visit.copy(startTime = "2030-01-15T12:00:00-06:00", endTime = "2030-01-15T12:20:00-06:00")
        val edited = mutate(EditAppointment(id, 2, moved), confirmed).proposal()
        val rescheduled = confirmed.copy(
            startTime = Instant.parse("2030-01-15T18:00:00Z"),
            endTime = Instant.parse("2030-01-15T18:20:00Z"),
            version = 3
        )
        assertTrue(edited == rescheduled)
    }

    @Test
    fun intrinsicErrorsPrecedeAbsenceAndStaleness() {
        val reversed = replacement.copy(endTime = unchanged.startTime)
        for (current in listOf(null, original)) {
            mutate(ChangeStatus("01", 1, "CONFIRMED"), current).rejects(Invalid(AppointmentField.ID))
            mutate(CancelAppointment(id, null, "Change"), current).rejects(Invalid(AppointmentField.EXPECTED_VERSION))
            mutate(ChangeStatus(id, 1, "CANCELLED"), current).rejects(Invalid(AppointmentField.STATUS))
            mutate(CancelAppointment(id, 1, "  "), current).rejects(Invalid(AppointmentField.CANCELLATION_REASON))
            mutate(EditAppointment(id, 1, reversed), current).rejects(Invalid(AppointmentField.END_TIME))
        }
        for (action in Action.values()) {
            mutate(command(action, 1), null).rejects(Missing)
            mutate(command(action, 1), original.copy(id = 38)).rejects(Missing)
        }
    }

    @Test
    fun cancellationPreservesTextAndRejectsStaleAndFreshWrites() {
        val cancelled = mutate(command(Action.CANCEL, original.version), original).proposal()
        assertTrue(cancelled == expected(Action.CANCEL, original, now))
        for (action in listOf(Action.CANCEL, Action.EDIT)) {
            mutate(command(action, original.version), cancelled).rejects(StaleVersion)
            mutate(command(action, cancelled.version), cancelled).rejects(InvalidTransition)
        }
    }

    @Test
    fun elapsedUnchangedEditChecksVersionThenOriginalTime() {
        for (at in listOf(original.startTime, original.endTime, original.endTime.plus(1, MICROS))) {
            mutate(EditAppointment(id, original.version - 1, unchanged), original, at).rejects(StaleVersion)
            mutate(EditAppointment(id, original.version, unchanged), original, at).rejects(InvalidTransition)
        }
    }

    @Test
    fun proposedStartIsCheckedOnlyForEditableVisits() {
        for (start in listOf(now.minus(1, MICROS), now)) {
            val edit = EditAppointment(id, original.version, unchanged.copy(startTime = start.toString()))
            mutate(edit, null).rejects(Missing)
            mutate(edit, original.copy(version = original.version + 1)).rejects(StaleVersion)
            mutate(edit, original.copy(status = COMPLETED)).rejects(InvalidTransition)
            mutate(edit, original).rejects(Invalid(AppointmentField.START_TIME))
        }
        val future = now.plus(1, MICROS)
        val edit = EditAppointment(id, original.version, unchanged.copy(startTime = future.toString()))
        assertTrue(mutate(edit, original).proposal() == original.copy(startTime = future, version = 5, updatedAt = now))
    }

    @Test
    fun identicalEditAdvancesVersionAndAudit() {
        val edit = EditAppointment(id, original.version, unchanged)
        assertTrue(mutate(edit, original).proposal() == original.copy(version = 5, updatedAt = now))
    }

    @Test
    fun emptyEditTextClearsBothFields() {
        val edit = EditAppointment(id, original.version, unchanged.copy(reason = "", notes = ""))
        val cleared = original.copy(reason = "", notes = "", version = 5, updatedAt = now)
        assertTrue(mutate(edit, original).proposal() == cleared)
    }

    @Test
    fun everyActionCanReachButNeverExceedTheVersionCeiling() {
        val penultimate = original.copy(version = MAX_VERSION - 1)
        val maximum = original.copy(version = MAX_VERSION)
        for (action in Action.values()) {
            val at = if (action == Action.COMPLETE || action == Action.NO_SHOW) original.endTime else now
            val result = mutate(command(action, MAX_VERSION - 1), penultimate, at)
            assertTrue(result.proposal() == expected(action, penultimate, at))
            mutate(command(action, MAX_VERSION), maximum, at).rejects(VersionExhausted)
        }
    }

    @Test
    fun versionCeilingDoesNotMaskEarlierFailures() {
        val maximum = original.copy(version = MAX_VERSION)
        val edit = EditAppointment(id, MAX_VERSION, unchanged.copy(startTime = now.toString()))
        mutate(edit.copy(expectedVersion = MAX_VERSION - 1), maximum).rejects(StaleVersion)
        mutate(edit, maximum, original.startTime).rejects(InvalidTransition)
        mutate(edit, maximum).rejects(Invalid(AppointmentField.START_TIME))
    }

    private fun command(action: Action, version: Long): AppointmentMutation = when (action) {
        Action.CONFIRM -> ChangeStatus(id, version, "CONFIRMED")
        Action.EDIT -> EditAppointment(id, version, replacement)
        Action.CANCEL -> CancelAppointment(id, version, "  Change of plans  ")
        Action.COMPLETE -> ChangeStatus(id, version, "COMPLETED")
        Action.NO_SHOW -> ChangeStatus(id, version, "NO_SHOW")
    }

    private fun expected(action: Action, current: AppointmentState, at: Instant): AppointmentState {
        val next = current.copy(updatedAt = at, version = current.version + 1)
        return when (action) {
            Action.CONFIRM -> next.copy(status = CONFIRMED)
            Action.EDIT -> next.copy(
                startTime = Instant.parse("2030-01-15T18:00:00Z"),
                endTime = Instant.parse("2030-01-15T18:40:00Z"),
                type = APPOINTMENT_TYPE_FOLLOW_UP,
                reason = " New visit ",
                notes = " New notes "
            )
            Action.CANCEL -> next.copy(status = CANCELLED, cancellationReason = "Change of plans")
            Action.COMPLETE -> next.copy(status = COMPLETED)
            Action.NO_SHOW -> next.copy(status = NO_SHOW)
        }
    }

    private fun rulesAt(at: Instant) = AppointmentRules(Clock.fixed(at, ZoneOffset.UTC))

    private fun mutate(
        command: AppointmentMutation,
        current: AppointmentState?,
        at: Instant = now
    ): AppointmentDecision {
        val snapshot = current?.copy()
        val decision = rulesAt(at).mutate(command, current)
        assertTrue(current == snapshot, "The original state changed")
        return decision
    }

    // Avoid including record contents in assertion diagnostics.
    private fun AppointmentDecision.proposal(): AppointmentState {
        assertTrue(this is Proposed, "Expected a proposal")
        return (this as Proposed).state
    }

    private fun AppointmentDecision.rejects(expected: AppointmentFailure) {
        assertTrue(this == expected, "Unexpected decision or failure field")
    }
}

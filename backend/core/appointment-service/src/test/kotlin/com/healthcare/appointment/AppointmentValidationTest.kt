package com.healthcare.appointment

import com.healthcare.appointment.model.AppointmentType
import com.healthcare.appointment.service.AppointmentFailure
import com.healthcare.appointment.service.AppointmentFailure.Invalid
import com.healthcare.appointment.service.AppointmentField
import com.healthcare.appointment.service.AppointmentRules
import com.healthcare.appointment.service.CancelAppointment
import com.healthcare.appointment.service.ChangeStatus
import com.healthcare.appointment.service.CreateAppointment
import com.healthcare.appointment.service.EditAppointment
import com.healthcare.appointment.service.Proposed
import com.healthcare.appointment.service.VisitFields
import com.healthcare.appointment.validation.AppointmentCommandValidator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppointmentValidationTest {
    private val rules = AppointmentRules(Clock.fixed(Instant.parse("2030-01-15T16:00:00Z"), ZoneOffset.UTC))
    private val visit = VisitFields("2030-01-15T17:00:00Z", "2030-01-15T17:20:00Z", "CONSULTATION")
    private val booking = CreateAppointment("Demo-a", "Demo-A", visit)
    private val supplementary = "\uD83D\uDE80"

    @Test
    fun rejectsLeadingZero() {
        assertEquals(Invalid(AppointmentField.ID), rules.mutate(ChangeStatus("01", 1, "CONFIRMED"), null))
    }

    @Test
    fun acceptsCanonicalPositiveLongIdsOnly() {
        for (value in listOf(1L, 9_007_199_254_740_993L, Long.MAX_VALUE)) {
            assertTrue(AppointmentCommandValidator.appointmentId(value.toString()) == value)
            assertEquals(AppointmentFailure.Missing, rules.mutate(EditAppointment(value.toString(), 1, visit), null))
        }
        for (value in listOf(
            null, "", " ", "0", "00", "0001", "-1", "+1", " 1", "1 ", "1\n", "1a", "1.0", "1e2",
            "\u0661", "1\uFF10", "9223372036854775808", "12345678901234567890"
        )) {
            assertEquals(Invalid(AppointmentField.ID), rules.mutate(CancelAppointment(value, 1, "Change"), null))
        }
    }

    @Test
    fun preservesCaseAndEnforcesBothReferenceBoundaries() {
        for (value in listOf("a", "9", "X-Y_0", "0" + "_".repeat(127))) {
            val created = rules.create(CreateAppointment(value, value, visit)) as Proposed
            assertTrue(created.state.patientId == value && created.state.providerId == value)
        }
        val state = (rules.create(booking) as Proposed).state
        assertTrue(state.patientId == booking.patientId && state.providerId == booking.providerId)
        for (value in listOf(
            null, "", " ", " a", "a ", "a\n", "a b", "_a", "-a", "a.b", "a/b", "é", "a\u0661", "a".repeat(129)
        )) {
            assertEquals(Invalid(AppointmentField.PATIENT_ID), rules.create(booking.copy(patientId = value)))
            assertEquals(Invalid(AppointmentField.PROVIDER_ID), rules.create(booking.copy(providerId = value)))
        }
    }

    @Test
    fun acceptsOnlyTheFiveNamedTypes() {
        val supported = mapOf(
            "CONSULTATION" to AppointmentType.APPOINTMENT_TYPE_CONSULTATION,
            "FOLLOW_UP" to AppointmentType.APPOINTMENT_TYPE_FOLLOW_UP,
            "CHECK_UP" to AppointmentType.APPOINTMENT_TYPE_CHECK_UP,
            "EMERGENCY" to AppointmentType.APPOINTMENT_TYPE_EMERGENCY,
            "SPECIALIST" to AppointmentType.APPOINTMENT_TYPE_SPECIALIST
        )
        for ((name, expected) in supported) {
            val created = rules.create(booking.copy(visit = visit.copy(type = name))) as Proposed
            assertEquals(expected, created.state.type)
        }
        for (value in listOf(null, "", "UNSPECIFIED", "UNRECOGNIZED", "OTHER", "1", "consultation", "CHECK_UP ")) {
            invalidVisit(visit.copy(type = value), AppointmentField.TYPE)
        }
    }

    @Test
    fun rejectsEveryNonemptyResource() {
        assertTrue(rules.create(booking.copy(resourceId = "")) is Proposed)
        for (value in listOf(" ", "\t", "unused")) {
            assertEquals(Invalid(AppointmentField.RESOURCE_ID), rules.create(booking.copy(resourceId = value)))
        }
    }

    @Test
    fun normalizesAbsentTextAndPreservesWhitespace() {
        val empty = (rules.create(booking) as Proposed).state
        assertTrue(empty.reason.isEmpty() && empty.notes.isEmpty())
        val submitted = visit.copy(reason = " \n ", notes = " \t note  ")
        val created = (rules.create(booking.copy(visit = submitted)) as Proposed).state
        assertTrue(created.reason == submitted.reason && created.notes == submitted.notes)
        val cleared = rules.mutate(EditAppointment("1", 1, visit), created.copy(id = 1)) as Proposed
        assertTrue(cleared.state.reason.isEmpty() && cleared.state.notes.isEmpty())
    }

    @Test
    fun countsReasonAndNotesByCodePoint() {
        val reason = supplementary.repeat(500)
        val notes = supplementary.repeat(1_000)
        val full = visit.copy(reason = reason, notes = notes)
        val created = rules.create(booking.copy(visit = full)) as Proposed
        assertTrue(created.state.reason == reason && created.state.notes == notes)
        invalidVisit(full.copy(reason = reason + supplementary), AppointmentField.REASON)
        invalidVisit(full.copy(notes = notes + supplementary), AppointmentField.NOTES)
    }

    @Test
    fun rejectsNulAndUnpairedSurrogatesInAllText() {
        for (value in listOf("a\u0000b", "\uD800", "\uDC00", "\uD800a", "a\uDC00", "\uDC00\uD800")) {
            invalidVisit(visit.copy(reason = value), AppointmentField.REASON)
            invalidVisit(visit.copy(notes = value), AppointmentField.NOTES)
            invalidCancellation(value)
        }
    }

    @Test
    fun measuresCancellationBeforeTrimming() {
        val current = (rules.create(booking) as Proposed).state.copy(id = 1)
        for (value in listOf("x", supplementary, supplementary.repeat(500), " " + supplementary.repeat(498) + "\t")) {
            val cancelled = rules.mutate(CancelAppointment("1", 1, value), current) as Proposed
            assertTrue(cancelled.state.cancellationReason == value.trim())
        }
        for (value in listOf(null, "", " ", "\t\n", "\u2003", supplementary.repeat(501), " " + supplementary.repeat(500))) {
            invalidCancellation(value)
        }
    }

    @Test
    fun requiresBoundedExpectedVersionForEveryMutation() {
        for (version in listOf(null, Long.MIN_VALUE, -1L, 0L, 9_007_199_254_740_992L, Long.MAX_VALUE)) {
            val expected = Invalid(AppointmentField.EXPECTED_VERSION)
            assertEquals(expected, rules.mutate(EditAppointment("1", version, visit), null))
            assertEquals(expected, rules.mutate(ChangeStatus("1", version, "CONFIRMED"), null))
            assertEquals(expected, rules.mutate(CancelAppointment("1", version, "Change"), null))
        }
    }

    @Test
    fun rejectsUnsupportedGenericTargets() {
        for (target in listOf(null, "", "SCHEDULED", "CANCELLED", "UNSPECIFIED", "UNRECOGNIZED", "4", "confirmed", "OTHER")) {
            assertEquals(Invalid(AppointmentField.STATUS), rules.mutate(ChangeStatus("1", 1, target), null))
        }
    }

    @Test
    fun diagnosticsContainOnlySafeCategories() {
        val marker = "sensitive-marker"
        val command = CancelAppointment(marker, 1, marker)
        val failure = rules.mutate(command, null)
        assertEquals(Invalid(AppointmentField.ID), failure)
        val fields = visit.copy(reason = marker, notes = marker)
        val create = CreateAppointment(marker, marker, fields)
        val proposal = rules.create(create) as Proposed
        for (value in listOf(command, failure, fields, create, proposal, proposal.state)) {
            assertTrue(marker !in value.toString())
        }
        assertTrue(setOf(AppointmentFailure.SlotConflict, AppointmentFailure.Internal).size == 2)
    }

    private fun invalidVisit(fields: VisitFields, field: AppointmentField) {
        assertEquals(Invalid(field), rules.create(booking.copy(visit = fields)))
        assertEquals(Invalid(field), rules.mutate(EditAppointment("1", 1, fields), null))
    }

    private fun invalidCancellation(value: String?) {
        assertEquals(
            Invalid(AppointmentField.CANCELLATION_REASON),
            rules.mutate(CancelAppointment("1", 1, value), null)
        )
    }
}

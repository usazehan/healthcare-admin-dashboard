package com.healthcare.appointment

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
import com.healthcare.appointment.validation.AppointmentTime
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit.MICROS
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppointmentTimeTest {
    private val now = Instant.parse("2030-01-15T16:00:00Z")
    private val rules = AppointmentRules(Clock.fixed(now, ZoneOffset.UTC))
    private val visit = VisitFields("2030-01-15T17:00:00Z", "2030-01-15T17:20:00Z", "CHECK_UP")
    private val booking = CreateAppointment("Synthetic-A", "Synthetic-B", visit)

    @Test
    fun convertsAcrossMidnightWithDifferentOffsets() {
        val fields = visit.copy(startTime = "2030-01-16T00:05:00+05:45", endTime = "2030-01-15T14:40:00-04:00")
        val state = (rules.create(booking.copy(visit = fields)) as Proposed).state
        assertEquals("2030-01-15T18:20:00Z", AppointmentTime.format(state.startTime))
        assertEquals("2030-01-15T18:40:00Z", AppointmentTime.format(state.endTime))
        val overnight = visit.copy(startTime = "2030-01-15T23:59:00Z", endTime = "2030-01-16T00:01:00Z")
        val result = rules.create(booking.copy(visit = overnight)) as Proposed
        assertEquals(result.state.startTime.plusSeconds(120), result.state.endTime)
    }

    @Test
    fun rejectsEqualOrReversedInstantsRegardlessOfLocalTime() {
        for (end in listOf(visit.startTime, "2030-01-15T16:59:59Z", "2030-01-15T18:00:00+01:00", "2030-01-15T18:00:00+02:00")) {
            invalid(visit.copy(endTime = end), AppointmentField.END_TIME)
        }
    }

    @Test
    fun rejectsInvalidCalendarsTimesAndOffsetShapes() {
        for (value in listOf(
            null, "", "2030-01-15", "2030-01-15T17:00:00", "2030-01-15T17:00Z",
            "2030-02-29T17:00:00Z", "2030-04-31T17:00:00Z", "2030-13-01T17:00:00Z",
            "2030-01-15T24:00:00Z", "2030-01-15T17:60:00Z", "2030-01-15T17:00:60Z",
            "2030-01-15T17:00:00.Z", "2030-01-15T17:00:00z", "2030-01-15T17:00:00Z ",
            "2030-01-15T17:00:00+01", "2030-01-15T17:00:00-0100", "2030-01-15T17:00:00+01:00:00",
            "2030-01-15T17:00:00+18:01", "2030-01-15T17:00:00-00:60", "2030-01-15T17:00:00Z[UTC]"
        )) {
            assertNull(AppointmentTime.parse(value))
            invalid(visit.copy(startTime = value), AppointmentField.START_TIME)
            invalid(visit.copy(endTime = value), AppointmentField.END_TIME)
        }
        assertEquals(Instant.parse("2032-02-29T17:00:00Z"), AppointmentTime.parse("2032-02-29T17:00:00+00:00"))
    }

    @Test
    fun guardsConversionAndFormattingBounds() {
        assertNull(AppointmentTime.parse("9999-12-31T23:59:59-01:00"))
        assertNull(AppointmentTime.parse("0000-01-01T00:00:00+01:00"))
        assertNull(AppointmentTime.parse("+999999999-12-31T23:59:59Z"))
        assertNull(AppointmentTime.format(Instant.MAX))
        assertNull(AppointmentTime.format(Instant.MIN))
        val last = "9999-12-31T23:59:59.999999Z"
        assertEquals(Instant.parse(last), AppointmentTime.parse(last))
        val outOfRange = AppointmentRules(Clock.fixed(Instant.MIN, ZoneOffset.UTC))
        assertEquals(AppointmentFailure.Internal, outOfRange.create(booking))
    }

    @Test
    fun acceptsExactMicrosecondsWithoutRounding() {
        val canonical = "2030-01-15T17:00:00.123456Z"
        for (fraction in listOf("123456", "123456000", "123456000000")) {
            val fields = visit.copy(startTime = "2030-01-15T11:00:00." + fraction + "-06:00")
            val state = (rules.create(booking.copy(visit = fields)) as Proposed).state
            assertEquals(Instant.parse(canonical), state.startTime)
            assertEquals(canonical, AppointmentTime.format(state.startTime))
        }
        for (fraction in listOf("1234567", "123456001", "1234560001", "00000000001")) {
            val value = "2030-01-15T17:10:00." + fraction + "Z"
            invalid(visit.copy(startTime = value), AppointmentField.START_TIME)
            invalid(visit.copy(endTime = value), AppointmentField.END_TIME)
        }
        assertNull(AppointmentTime.format(now.plusNanos(1)))
    }

    @Test
    fun requiresStrictlyFutureStartOnTheMicrosecondGrid() {
        val clock = Clock.fixed(now.plusNanos(999), ZoneOffset.UTC)
        val policy = AppointmentRules(clock)
        for (start in listOf(now.minus(1, MICROS), now)) {
            val command = booking.copy(visit = visit.copy(startTime = start.toString()))
            assertEquals(Invalid(AppointmentField.START_TIME), policy.create(command))
        }
        val start = now.plus(1, MICROS)
        val end = start.plus(1, MICROS)
        val fields = visit.copy(startTime = start.toString(), endTime = end.toString())
        val state = (policy.create(booking.copy(visit = fields)) as Proposed).state
        assertEquals(now, state.createdAt)
        assertEquals(now, state.updatedAt)
        assertEquals(start, state.startTime)
        assertEquals(end, state.endTime)
    }

    @Test
    fun samplesOnceForEachTimeDependentDecision() {
        val clock = CountingClock(now.plusNanos(123_456_999))
        val policy = AppointmentRules(clock)
        val state = (policy.create(booking) as Proposed).state.copy(id = 1)
        assertEquals(1, clock.reads)
        assertEquals(now.plusNanos(123_456_000), state.createdAt)
        assertEquals(state.createdAt, state.updatedAt)
        val commands = listOf(
            EditAppointment("1", 1, visit), CancelAppointment("1", 1, "Change"), ChangeStatus("1", 1, "CONFIRMED"),
            ChangeStatus("1", 1, "COMPLETED"), ChangeStatus("1", 1, "NO_SHOW")
        )
        for ((index, command) in commands.withIndex()) {
            val at = if (index < 3) state.startTime.minus(1, MICROS) else state.endTime
            val sample = CountingClock(at.plusNanos(999))
            val result = AppointmentRules(sample).mutate(command, state) as Proposed
            assertEquals(1, sample.reads)
            assertEquals(at, result.state.updatedAt)
        }
        val blocked = CountingClock(state.startTime)
        assertEquals(AppointmentFailure.InvalidTransition, AppointmentRules(blocked).mutate(commands.first(), state))
        assertEquals(1, blocked.reads)
    }

    @Test
    fun validatesAndChecksAuthoritativeVersionBeforeSampling() {
        val current = (rules.create(booking) as Proposed).state.copy(id = 1)
        val clock = CountingClock(now)
        val policy = AppointmentRules(clock)
        val edit = EditAppointment("1", 1, visit)
        assertEquals(Invalid(AppointmentField.ID), policy.mutate(edit.copy(id = ""), current))
        assertEquals(AppointmentFailure.Missing, policy.mutate(edit, null))
        assertEquals(AppointmentFailure.StaleVersion, policy.mutate(edit.copy(expectedVersion = 2), current))
        assertEquals(0, clock.reads)
    }

    @Test
    fun clockZoneCannotChangeAnInstant() {
        val expected = rules.create(booking)
        assertTrue(expected is Proposed)
        for (zone in listOf("Pacific/Kiritimati", "America/Chicago", "Asia/Kathmandu")) {
            val policy = AppointmentRules(Clock.fixed(now, ZoneId.of(zone)))
            assertTrue(policy.create(booking) == expected)
        }
    }

    private fun invalid(fields: VisitFields, field: AppointmentField) {
        assertEquals(Invalid(field), rules.create(booking.copy(visit = fields)))
        assertEquals(Invalid(field), rules.mutate(EditAppointment("1", 1, fields), null))
    }

    private class CountingClock(private val at: Instant) : Clock() {
        var reads = 0
            private set

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = error("Unexpected zone conversion")
        override fun instant(): Instant = at.plusSeconds(3600L * reads++)
    }
}

package com.healthcare.appointment.validation

import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit.MICROS

internal object AppointmentTime {
    // Only zeroes may follow the first six digits. Strip those before the JDK's nine-digit parser.
    private val timestamp = Regex(
        """([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2})(?:(\.[0-9]{1,6})0*)?(Z|[+-][0-9]{2}:[0-9]{2})"""
    )

    // Converting a four-digit local year to UTC can cross the wire format's year boundary.
    private val utcRange = Instant.parse("0000-01-01T00:00:00Z")..Instant.parse("9999-12-31T23:59:59.999999Z")

    fun parse(value: String?): Instant? {
        val (local, fraction, offset) = timestamp.matchEntire(value ?: return null)?.destructured ?: return null
        return try {
            OffsetDateTime.parse(local + fraction + offset).toInstant().takeIf { it in utcRange }
        } catch (_: DateTimeException) {
            null
        }
    }

    fun format(value: Instant): String? =
        value.takeIf { it in utcRange && it.nano % 1_000 == 0 }?.toString()

    fun sample(clock: Clock): Instant? =
        clock.instant().truncatedTo(MICROS).takeIf { it in utcRange }
}

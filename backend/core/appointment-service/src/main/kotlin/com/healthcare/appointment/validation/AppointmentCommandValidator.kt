package com.healthcare.appointment.validation

import com.healthcare.appointment.model.AppointmentType
import com.healthcare.appointment.service.AppointmentDecision
import com.healthcare.appointment.service.AppointmentFailure.Invalid
import com.healthcare.appointment.service.AppointmentField
import com.healthcare.appointment.service.VisitFields
import java.time.Instant

internal class ValidVisit(
    val start: Instant,
    val end: Instant,
    val type: AppointmentType,
    val reason: String,
    val notes: String
)

internal object AppointmentCommandValidator {
    private val decimalId = Regex("[1-9][0-9]{0,18}")
    private val reference = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

    fun appointmentId(value: String?): Long? = value?.takeIf(decimalId::matches)?.toLongOrNull()

    fun isReference(value: String): Boolean = reference.matches(value)

    fun cancellation(value: String?): String? =
        value?.takeIf { validText(it, 500) }?.trim()?.takeIf { it.isNotEmpty() }

    fun visit(fields: VisitFields, accept: (ValidVisit) -> AppointmentDecision): AppointmentDecision {
        val start = AppointmentTime.parse(fields.startTime) ?: return Invalid(AppointmentField.START_TIME)
        val end = AppointmentTime.parse(fields.endTime) ?: return Invalid(AppointmentField.END_TIME)
        if (end <= start) return Invalid(AppointmentField.END_TIME)
        val type = when (fields.type) {
            "CONSULTATION" -> AppointmentType.APPOINTMENT_TYPE_CONSULTATION
            "FOLLOW_UP" -> AppointmentType.APPOINTMENT_TYPE_FOLLOW_UP
            "CHECK_UP" -> AppointmentType.APPOINTMENT_TYPE_CHECK_UP
            "EMERGENCY" -> AppointmentType.APPOINTMENT_TYPE_EMERGENCY
            "SPECIALIST" -> AppointmentType.APPOINTMENT_TYPE_SPECIALIST
            else -> return Invalid(AppointmentField.TYPE)
        }
        val reason = fields.reason.orEmpty()
        val notes = fields.notes.orEmpty()
        if (!validText(reason, 500)) return Invalid(AppointmentField.REASON)
        if (!validText(notes, 1_000)) return Invalid(AppointmentField.NOTES)
        return accept(ValidVisit(start, end, type, reason, notes))
    }

    private fun validText(value: String, limit: Int): Boolean {
        var index = 0
        var count = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            // codePointAt returns a surrogate code unit only for an unpaired surrogate.
            if (point == 0 || point in 0xD800..0xDFFF || ++count > limit) return false
            index += Character.charCount(point)
        }
        return true
    }
}

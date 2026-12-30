package com.healthcare.appointment.service

internal sealed interface AppointmentDecision

internal data class Proposed(val state: AppointmentState) : AppointmentDecision

internal enum class AppointmentField {
    ID, PATIENT_ID, PROVIDER_ID, RESOURCE_ID, START_TIME, END_TIME, TYPE,
    REASON, NOTES, EXPECTED_VERSION, STATUS, CANCELLATION_REASON
}

/** Failures carry only safe categories. Slot conflicts require authoritative persistence evidence. */
internal sealed interface AppointmentFailure : AppointmentDecision {
    data class Invalid(val field: AppointmentField) : AppointmentFailure
    data object Missing : AppointmentFailure
    data object StaleVersion : AppointmentFailure
    data object InvalidTransition : AppointmentFailure
    data object VersionExhausted : AppointmentFailure
    data object SlotConflict : AppointmentFailure
    data object Internal : AppointmentFailure
}

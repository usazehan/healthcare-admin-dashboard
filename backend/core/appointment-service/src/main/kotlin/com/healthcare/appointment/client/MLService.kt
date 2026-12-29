package com.healthcare.appointment.client

import com.healthcare.appointment.v1.AppointmentType
import com.healthcare.ml.v1.MLServiceGrpc
import com.healthcare.ml.v1.NoShowPrediction
import com.healthcare.ml.v1.PredictNoShowRequest

// Dormant adapter. A future caller must own the channel and supply a deadline-bound stub.
class MLService(private val stub: MLServiceGrpc.MLServiceBlockingStub) {
    fun predictNoShow(
            patientId: String,
            providerId: String,
            appointmentId: String,
            startTime: String,
            appointmentType: AppointmentType,
            features: Map<String, String>
    ): NoShowPrediction {
        val request =
                PredictNoShowRequest.newBuilder()
                        .setPatientId(patientId)
                        .setAppointmentId(appointmentId)
                        .setStartTime(startTime)
                        .setProviderId(providerId)
                        .setType(appointmentType)
                        .putAllAdditionalData(features)
                        .build()

        return stub.predictNoShow(request)
    }
}

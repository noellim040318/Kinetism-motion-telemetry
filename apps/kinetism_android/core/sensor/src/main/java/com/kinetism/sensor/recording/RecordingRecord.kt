package com.kinetism.sensor.recording

import java.util.UUID

/** Who produced a label. Only [CLINICIAN_CONFIRMED] is ground truth. */
enum class LabelProvenance {
    CLINICIAN_CONFIRMED,
    AI_PREDICTION,
    AUTOMATIC_ESTIMATE,
}

/**
 * An MMT grade (0..5) linked to a recording through an assessment. Kept apart from the
 * recording: a new recording never inherits an earlier grade.
 */
data class MmtLabel(
    val recordingId: UUID,
    val assessmentId: OpaqueRef,
    val grade: Int,
    val provenance: LabelProvenance,
) {
    init {
        require(grade in 0..5) { "MMT grade must be 0..5" }
    }

    val isGroundTruth: Boolean get() = provenance == LabelProvenance.CLINICIAN_CONFIRMED
}

/** Everything held locally about one recording, with ownership and transfer kept separate. */
data class RecordingRecord(
    val metadata: RecordingMetadata,
    val ownership: RecordingOwnership,
    val lifecycle: RecordingLifecycle = RecordingLifecycle(),
    val transfer: RecordingTransfer = RecordingTransfer.LOCAL,
) {
    init {
        val leavesPhone = transfer.destination == TransferDestination.LOCAL_WIFI || transfer.destination == TransferDestination.REMOTE_SERVER
        require(!leavesPhone || metadata.origin == DataOrigin.AUTHORIZED_RESEARCH) {
            "only research data may be sent over Wi-Fi or to a server"
        }
    }

    /** Research export view: no account reference. */
    fun exportMetadata(): RecordingMetadata = metadata
}

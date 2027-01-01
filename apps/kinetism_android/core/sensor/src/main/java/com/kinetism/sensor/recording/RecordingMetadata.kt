package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.Source
import java.util.UUID

enum class AuthorizationStatus {
    NOT_GRANTED,
    GRANTED,
    WITHDRAWN,
}

/**
 * What was granted when this recording was captured: a historical record only. It is never
 * consulted to allow a later export or training; [ResearchTransferPolicy] evaluates the
 * authorization that is current at the time of the operation. Separate from login and from
 * clinical care. The default is [NOT_GRANTED].
 */
data class ResearchAuthorization(
    val status: AuthorizationStatus = AuthorizationStatus.NOT_GRANTED,
    val consentRef: OpaqueRef? = null,
) {
    init {
        require(status != AuthorizationStatus.GRANTED || consentRef != null) { "granted authorization needs a consent reference" }
    }

    val isGranted: Boolean get() = status == AuthorizationStatus.GRANTED

    companion object {
        val NOT_GRANTED = ResearchAuthorization()
    }
}

/** Calibration values frozen at recording start; a later recalibration never rewrites them. */
data class CalibrationSnapshot(
    val reference: OpaqueRef,
    val upperOffset: Quat?,
    val forearmOffset: Quat?,
    val capturedAtUtcMillis: Long,
) {
    init {
        require(capturedAtUtcMillis >= 0) { "calibration time must not be negative" }
    }
}

/**
 * Exportable research metadata of one recording. It holds no name, e-mail, token or account
 * reference (see [RecordingOwnership]) and no clinical grade: a grade is linked later through
 * [assessmentId] as a [MmtLabel].
 */
data class RecordingMetadata(
    val recordingId: UUID,
    val parentSessionId: UUID? = null,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    /** Wire protocol the raw packets follow. */
    val protocolVersion: String = PROTOCOL_PHYSIO_A_CSV8,
    val participantRef: ParticipantRef? = null,
    val trigger: RecordingTrigger,
    val origin: DataOrigin,
    val sensorSource: Source,
    val purpose: RecordingPurpose,
    val exerciseId: OpaqueRef? = null,
    val movement: Movement? = null,
    val side: Side? = null,
    val movementType: MovementType? = null,
    val assistance: Assistance? = null,
    val gravity: GravityCondition? = null,
    val calibrationRef: OpaqueRef? = null,
    val calibration: CalibrationSnapshot? = null,
    val research: ResearchAuthorization = ResearchAuthorization.NOT_GRANTED,
    /** Links the recording to a clinical assessment, and so to a confirmed label. */
    val assessmentId: OpaqueRef? = null,
    val utcStartMillis: Long,
    val monotonicStartNanos: Long,
    val appVersion: OpaqueRef,
    val firmwareVersion: OpaqueRef? = null,
) {
    init {
        require(schemaVersion >= 1) { "schema version must be at least 1" }
        require(protocolVersion.isNotBlank()) { "protocol version must not be blank" }
        require(utcStartMillis >= 0) { "UTC start must not be negative" }
        require(monotonicStartNanos >= 0) { "monotonic start must not be negative" }
        require(sensorSource != Source.NONE) { "a recording needs a sensor source" }
        require(calibration == null || calibrationRef == null || calibration.reference == calibrationRef) {
            "calibration reference does not match the snapshot"
        }
        require(sensorSource != Source.SIMULATOR || origin.isArtificial) { "simulator data must be SYNTHETIC or ENGINEERING_TEST" }
        require(origin != DataOrigin.SYNTHETIC || sensorSource == Source.SIMULATOR) { "SYNTHETIC data must come from the simulator" }
        if (origin.isArtificial) {
            require(participantRef == null) { "test and synthetic data have no participant" }
            require(!research.isGranted) { "test and synthetic data cannot carry research authorization" }
            require(assessmentId == null) { "test and synthetic data cannot link to a clinical assessment" }
        }
        if (origin == DataOrigin.AUTHORIZED_RESEARCH) {
            require(participantRef != null) { "research data needs a pseudonymous participant" }
            require(research.isGranted) { "research data needs granted authorization" }
        }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val PROTOCOL_PHYSIO_A_CSV8 = "physio_a_csv8_v1"
    }
}

/**
 * Local-only ownership of a recording. Never part of an export: [RecordingRecord.exportMetadata]
 * leaves it out.
 */
data class RecordingOwnership(
    val ownerAccountRef: String,
) {
    init {
        require(ownerAccountRef.isNotBlank()) { "owner account reference must not be blank" }
    }

    /** Hides the account reference from logs. */
    override fun toString(): String = "RecordingOwnership(ownerAccountRef=<hidden>)"
}

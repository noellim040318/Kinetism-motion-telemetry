package com.kinetism.sensor.recording

import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.sensor.Source
import java.util.UUID

enum class RecordingEventType {
    RECORDING_STARTED,
    CALIBRATION_CHANGED,
    EXERCISE_STARTED,
    MOVEMENT_CUE,
    REPETITION_STARTED,
    REPETITION_COMPLETED,
    EXERCISE_PAUSED,
    EXERCISE_RESUMED,
    EXERCISE_COMPLETED,
    SENSOR_DISCONNECTED,
    SENSOR_RECONNECTED,
    SOURCE_CHANGED,
    ASSISTANCE_CHANGED,
    RECORDING_STOPPED,
    RECORDING_INTERRUPTED,
    RECORDING_FAILED,
}

/** Fixed reasons instead of free text, so no identifiable clinical information can slip in. */
enum class EventReason {
    USER_REQUEST,
    SENSOR_LOST,
    APP_BACKGROUNDED,
    LOW_BATTERY,
    STORAGE_FULL,
    PROCESS_DIED,
    INTERNAL_ERROR,
    OUTPUT_ERROR,
    AUTHORIZATION_WITHDRAWN,
    AUTHORIZATION_EXPIRED,
    ACCOUNT_CHANGED,
    SCOPE_CANCELLED,
    UNKNOWN,
}

data class RecordingEvent(
    val recordingId: UUID,
    /** Order within the recording, from 0. */
    val index: Long,
    val type: RecordingEventType,
    val atMonotonicNanos: Long,
    val atUtcMillis: Long? = null,
    /** Required for repetition events, forbidden otherwise. */
    val repetitionIndex: Int? = null,
    val reason: EventReason? = null,
    /** Required for [RecordingEventType.SOURCE_CHANGED]. */
    val newSource: Source? = null,
    /** Required for [RecordingEventType.ASSISTANCE_CHANGED]. */
    val newAssistance: Assistance? = null,
    /** Required for [RecordingEventType.CALIBRATION_CHANGED]. */
    val calibrationRef: OpaqueRef? = null,
) {
    init {
        require(index >= 0) { "event index must not be negative" }
        require(atMonotonicNanos >= 0) { "event time must not be negative" }
        require(atUtcMillis == null || atUtcMillis >= 0) { "event UTC time must not be negative" }
        val isRepetition = type == RecordingEventType.REPETITION_STARTED || type == RecordingEventType.REPETITION_COMPLETED
        require(isRepetition == (repetitionIndex != null)) { "repetition index belongs to repetition events only" }
        require(repetitionIndex == null || repetitionIndex >= 0) { "repetition index must not be negative" }
        require((type == RecordingEventType.SOURCE_CHANGED) == (newSource != null)) { "new source belongs to SOURCE_CHANGED only" }
        require(newSource != Source.NONE) { "new source must be a real source" }
        require((type == RecordingEventType.ASSISTANCE_CHANGED) == (newAssistance != null)) { "new assistance belongs to ASSISTANCE_CHANGED only" }
        require((type == RecordingEventType.CALIBRATION_CHANGED) == (calibrationRef != null)) { "calibration reference belongs to CALIBRATION_CHANGED only" }
    }
}

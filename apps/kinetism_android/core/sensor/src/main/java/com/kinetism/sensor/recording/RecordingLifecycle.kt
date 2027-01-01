package com.kinetism.sensor.recording

enum class RecordingState {
    IDLE,
    STARTING,
    RECORDING,
    STOPPING,
    COMPLETED,
    INTERRUPTED,
    RECOVERED,
    FAILED,
    ;

    fun canMoveTo(next: RecordingState): Boolean = next in
        when (this) {
            IDLE -> setOf(STARTING)
            STARTING -> setOf(RECORDING, INTERRUPTED, FAILED)
            RECORDING -> setOf(STOPPING, INTERRUPTED, FAILED)
            STOPPING -> setOf(COMPLETED, INTERRUPTED, FAILED)
            INTERRUPTED -> setOf(RECOVERED, FAILED)
            COMPLETED, RECOVERED, FAILED -> emptySet()
        }
}

data class InterruptionInfo(
    val reason: EventReason,
    val atMonotonicNanos: Long,
    val atUtcMillis: Long? = null,
) {
    init {
        require(atMonotonicNanos >= 0) { "interruption time must not be negative" }
        require(atUtcMillis == null || atUtcMillis >= 0) { "interruption UTC time must not be negative" }
    }
}

/** State of the recording itself. Whether it was uploaded is [RecordingTransfer], not this. */
data class RecordingLifecycle(
    val state: RecordingState = RecordingState.IDLE,
    /** Kept after [RecordingState.RECOVERED] so the recovery never hides the interruption. */
    val interruption: InterruptionInfo? = null,
    val failureReason: EventReason? = null,
    val recoveredAtUtcMillis: Long? = null,
) {
    init {
        require(state != RecordingState.INTERRUPTED && state != RecordingState.RECOVERED || interruption != null) { "$state needs interruption information" }
        require(state != RecordingState.FAILED || failureReason != null) { "FAILED needs a failure reason" }
        require(state != RecordingState.RECOVERED || recoveredAtUtcMillis != null) { "RECOVERED needs a recovery time" }
        require(recoveredAtUtcMillis == null || state == RecordingState.RECOVERED) { "recovery time belongs to RECOVERED only" }
    }

    fun moveTo(
        next: RecordingState,
        interruption: InterruptionInfo? = null,
        failureReason: EventReason? = null,
        recoveredAtUtcMillis: Long? = null,
    ): RecordingLifecycle {
        check(state.canMoveTo(next)) { "cannot move from $state to $next" }
        return RecordingLifecycle(
            state = next,
            interruption = interruption ?: this.interruption,
            failureReason = failureReason,
            recoveredAtUtcMillis = recoveredAtUtcMillis,
        )
    }
}

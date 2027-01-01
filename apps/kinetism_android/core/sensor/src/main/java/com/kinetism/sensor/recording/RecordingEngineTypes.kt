package com.kinetism.sensor.recording

import java.util.UUID

data class RecordingEngineConfig(
    /** Notifications and events the queue holds before submissions are reported as dropped. */
    val bufferCapacity: Int = 512,
    /** Longest wait for the consumer to drain the queue when stopping. */
    val drainTimeoutMillis: Long = 5_000,
    /** Longest wait for each sink open, final event and close call. */
    val sinkTimeoutMillis: Long = 5_000,
    /** Least time between two published statistics snapshots while recording. */
    val statsIntervalNanos: Long = 250_000_000,
    /**
     * Sinks that did not answer in time and may still hold a thread. A new recording is refused
     * while this many are outstanding, so abandoned work stays bounded.
     */
    val maxAbandonedOutputs: Int = 2,
    /**
     * Longest wait for the sink's `close`, where a sink may finalize and verify everything it
     * wrote. A file sink needs more than one write does.
     */
    val closeTimeoutMillis: Long = sinkTimeoutMillis,
) {
    /** Longest a stop can take: drain, one wait for the cancelled consumer, closing event, close. */
    val maxFinalizationMillis: Long get() = drainTimeoutMillis + 2 * sinkTimeoutMillis + closeTimeoutMillis

    init {
        require(bufferCapacity >= 1) { "buffer capacity must be at least 1" }
        require(drainTimeoutMillis > 0 && sinkTimeoutMillis > 0 && closeTimeoutMillis > 0) { "timeouts must be positive" }
        require(statsIntervalNanos >= 0) { "statistics interval must not be negative" }
        require(maxAbandonedOutputs >= 1) { "at least one abandoned output must be tolerated" }
    }
}

enum class SubmitResult {
    ACCEPTED,

    /** The queue was full: this notification is lost and counted as a buffer drop. */
    DROPPED_BUFFER_FULL,

    /** No recording was accepting notifications. Not counted. */
    REJECTED_NOT_RECORDING,
}

enum class StartRejection {
    ALREADY_RECORDING,
    NOT_AUTHORIZED,
    SINK_OPEN_FAILED,

    /** Too many earlier sinks never answered and may still be running. */
    OUTPUT_UNAVAILABLE,
    ENGINE_RELEASED,
}

sealed class StartResult {
    data class Started(
        val recordingId: UUID,
    ) : StartResult()

    data class Rejected(
        val reason: StartRejection,
        val denial: DenyReason? = null,
    ) : StartResult()
}

/**
 * Immutable snapshot of one recording's counters.
 *
 * Accounting: [received] counts notifications that passed the acceptance gate while the
 * recording was accepting. Each is either enqueued or dropped, so
 * `received == enqueued + bufferDrops`. Each enqueued notification ends as decoded, malformed,
 * inconsistent, a processing error, or [unprocessed]. For a normally finished recording
 * without losses: `received == decoded + malformed + inconsistent + bufferDrops`.
 */
data class RecordingStats(
    val recordingId: UUID? = null,
    val lifecycle: RecordingLifecycle = RecordingLifecycle(),
    val received: Long = 0,
    val enqueued: Long = 0,
    /** Local queue overflow. Not sensor transmission loss. */
    val bufferDrops: Long = 0,
    val decoded: Long = 0,
    val malformed: Long = 0,
    val inconsistent: Long = 0,
    val processingErrors: Long = 0,
    val outputErrors: Long = 0,
    val packetsWritten: Long = 0,
    val samplesWritten: Long = 0,
    val eventsWritten: Long = 0,
    val eventsDropped: Long = 0,

    /** Notifications accepted but deliberately not output, because authorization was lost or output failed. Part of [unprocessed]. */
    val discarded: Long = 0,

    /** Times two threads were inside `submit` at once. The production contract allows none. */
    val concurrentSubmissions: Long = 0,
    val upperReadings: Long = 0,
    val forearmReadings: Long = 0,
    val bothSensorFrames: Long = 0,
    val disconnections: Long = 0,
    val maxQueueDepth: Long = 0,
    val maxReceiveGapNanos: Long? = null,
    val durationNanos: Long? = null,
) {
    /** Enqueued notifications that reached a decoder outcome or failed in processing. */
    val resolved: Long get() = decoded + malformed + inconsistent + processingErrors

    /** Enqueued notifications not resolved: still queued, or abandoned at failure or cancellation. */
    val unprocessed: Long get() = (enqueued - resolved).coerceAtLeast(0)

    val receivedEqualsEnqueuedPlusDrops: Boolean get() = received == enqueued + bufferDrops

    /** The strict identity for a finished recording with no loss other than counted buffer drops. */
    val fullyAccounted: Boolean
        get() = receivedEqualsEnqueuedPlusDrops &&
            unprocessed == 0L &&
            processingErrors == 0L &&
            received == decoded + malformed + inconsistent + bufferDrops
}

/** Final result of one recording. [record] carries the final lifecycle and a LOCAL_ONLY transfer. */
data class RecordingSummary(
    val record: RecordingRecord,
    val stats: RecordingStats,
    val quality: RecordingQuality,
) {
    val recordingId: UUID get() = record.metadata.recordingId
    val state: RecordingState get() = record.lifecycle.state
}

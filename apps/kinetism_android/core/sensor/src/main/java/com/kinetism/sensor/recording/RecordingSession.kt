package com.kinetism.sensor.recording

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal sealed interface QueueItem

/** A notification as received: id, monotonic time and a private copy of the bytes. Nothing parsed. */
internal class NotificationItem(
    val packetId: Long,
    val atNanos: Long,
    val payload: ByteArray,
) : QueueItem

internal class EventItem(
    val event: RecordingEvent,
) : QueueItem

/** Everything that belongs to one recording. A new recording gets a new instance, so no state or queued item crosses sessions. */
internal class RecordingSession(
    val record: RecordingRecord,
    val sink: RecordingSink,
    capacity: Int,
    val startNanos: Long,
    val decoder: RecordingPacketDecoder,
    /** The only dispatcher that runs sink calls for this recording. */
    val lane: CoroutineDispatcher,
) {
    val id = record.metadata.recordingId
    val channel = Channel<QueueItem>(capacity)

    /** The acceptance gate. Once false it never becomes true again. */
    @Volatile var accepting = true

    /** Submissions between passing the gate and finishing their counter updates. */
    val inFlight = AtomicInteger()
    val activeSubmitters = AtomicInteger()
    val concurrentSubmissions = AtomicLong()
    val discarded = AtomicLong()
    val nextPacketId = AtomicLong()
    val nextEventIndex = AtomicLong()
    val endNanos = AtomicLong(-1)
    val lastReceiveNanos = AtomicLong(-1)
    val maxGapNanos = AtomicLong(-1)
    val queued = AtomicLong()
    val maxQueueDepth = AtomicLong()

    val received = AtomicLong()
    val enqueued = AtomicLong()
    val bufferDrops = AtomicLong()
    val decoded = AtomicLong()
    val malformed = AtomicLong()
    val inconsistent = AtomicLong()
    val processingErrors = AtomicLong()
    val outputErrors = AtomicLong()
    val packetsWritten = AtomicLong()
    val samplesWritten = AtomicLong()
    val eventsWritten = AtomicLong()
    val eventsDropped = AtomicLong()
    val upperReadings = AtomicLong()
    val forearmReadings = AtomicLong()
    val bothSensorFrames = AtomicLong()
    val disconnections = AtomicLong()

    /** Set when queued items must be counted but not processed or written. */
    @Volatile var discarding = false

    @Volatile var outputFailed = false

    /** True only when the consumer ended because the queue was closed and fully taken. */
    @Volatile var consumerNormal = false

    /** The consumer threw something it could not handle. Cancellation is not an error. */
    @Volatile var consumerError = false

    @Volatile var lifecycle = RecordingLifecycle()

    @Volatile var lastPublishNanos = Long.MIN_VALUE

    /** Why authorization ended this recording, if it did. */
    val revocation = AtomicReference<DenyReason?>(null)
    val finishing = AtomicBoolean(false)
    val done = CompletableDeferred<RecordingSummary>()
    lateinit var consumer: Job

    /** Closes the gate and fixes the end of the observation window, once. */
    fun closeGate(nowNanos: Long) {
        accepting = false
        endNanos.compareAndSet(-1, nowNanos)
    }
}

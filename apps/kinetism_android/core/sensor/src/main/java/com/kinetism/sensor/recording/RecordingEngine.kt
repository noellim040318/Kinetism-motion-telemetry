package com.kinetism.sensor.recording

import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.ContinuationInterceptor

/**
 * Records one session at a time from raw sensor notifications. It does no Bluetooth, file or
 * database work and knows nothing about `SensorLink`.
 *
 * Example:
 * ```
 * val engine = RecordingEngine(scope)
 * val started = engine.start(metadata, ownership, sink, authorization)
 * engine.submit(bytes)                 // from the Bluetooth callback
 * engine.recordEvent(RecordingEventType.EXERCISE_STARTED)
 * val summary = engine.stop()          // drains, finalizes, closes the sink
 * ```
 *
 * ## Architecture
 * [submit] runs in the caller's thread and only checks the gate, reads the monotonic clock,
 * reserves a packet id, copies the bytes and tries to enqueue them in a bounded channel. One
 * consumer coroutine, a child of the caller's [scope], takes items in order, decodes them with
 * [RecordingPacketDecoder] and writes to the [RecordingSink]. A full queue rejects the new item
 * (never an old one) and counts a buffer drop.
 *
 * ## Output isolation
 * Every sink call, from `open` to `close`, and the decoding run on a per-recording **output
 * lane** (by default one slot of `Dispatchers.IO`), never on the caller's thread. Callers of
 * [stop], [interrupt] and [release] only suspend, so they never block the UI thread.
 *
 * ## One finalization path
 * Every way a recording can end goes through the same code, which runs in an engine-owned
 * cleanup scope, never inside the consumer and never in the caller:
 * stop, interrupt, release, authorization withdrawal or expiry, account change, output failure,
 * consumer failure, and cancellation of the parent scope. The cleanup scope is deliberately not
 * a child of [scope], so it can still close the sink after the parent is cancelled; it is
 * bounded by the timeouts and ends with the recording. The first request wins. Others wait for
 * the same summary. Nothing needs a second call from the application. Once the summary is
 * published, a later call changes nothing.
 *
 * Order: close the gate, wait for submissions already past it, close the queue, drain or
 * discard the queue, write the closing event, close the sink, publish the summary, free the
 * engine.
 *
 * ## Non-responsive output
 * Kotlin cancellation cannot stop blocking code, such as a filesystem call that never returns.
 * The engine therefore waits for the sink with timeouts, and a timeout makes the recording
 * FAILED instead of waiting. When the consumer or a sink call does not stop after being
 * cancelled, the engine does not call that sink again, because a second call could overlap the
 * stuck one. Finalization is then unverified and reported FAILED. The stuck thread stays stuck
 * until the sink returns. It is counted in [abandonedOutputs], decreases when the call finally
 * returns, and new recordings are refused while [RecordingEngineConfig.maxAbandonedOutputs]
 * are outstanding, so abandoned work is bounded. Each recording has its own sink, session
 * state and lane, so a late return only touches the old sink and the old, already published,
 * session. The worst-case time of a stop is [RecordingEngineConfig.maxFinalizationMillis].
 * A sink that stalls during recording is noticed at the next stop or through queue drops.
 *
 * ## Accounting boundary
 * A notification counts as received if and only if it passed the acceptance gate and reached
 * the enqueue attempt. Finalization closes the gate first and then waits for submissions
 * already past it, so every counted notification is in the final statistics. Notifications
 * arriving after the gate closed are rejected and not counted.
 *
 * ## Ordering and the single-producer contract
 * The production contract is **one producer**: the Bluetooth callback, which Android runs
 * serially. With one producer, packet ids, receive timestamps and queue order all agree: ids
 * rise by one, timestamps never decrease, and the consumer writes in that order. Each packet
 * always carries its own id and its own timestamp. With several concurrent producer threads
 * the engine stays safe and exact in its counts, but id, timestamp and queue order may differ
 * between threads, because ids are reserved before enqueueing; no lock or sort is added to
 * keep them aligned. The engine counts overlapping calls in
 * [RecordingStats.concurrentSubmissions]. The code that connects `BleSource` must check that
 * it is 0. [recordEvent] may be called from other threads.
 *
 * Packet ids are reserved for every notification that passes the gate, including drops, so a
 * gap in the ids of the written packets marks a drop. They are local and are not sensor
 * sequence numbers.
 *
 * ## Authorization loss
 * See [updateAuthorization].
 */
class RecordingEngine(
    scope: CoroutineScope,
    private val clock: RecordingClock = RecordingClock.SYSTEM,
    private val config: RecordingEngineConfig = RecordingEngineConfig(),
    private val newRecordingId: () -> UUID = UUID::randomUUID,
    private val decoderFor: (UUID) -> RecordingPacketDecoder = { RecordingPacketDecoder(it) },
    /** Makes the output lane of one recording. Tests pass a test dispatcher. */
    private val laneFactory: () -> CoroutineDispatcher = { Dispatchers.IO.limitedParallelism(1) },
) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val engineScope = CoroutineScope(scope.coroutineContext + job)
    private val cleanupScope = CoroutineScope(SupervisorJob() + (scope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.Default))
    private val busy = AtomicBoolean(false)
    private val abandoned = AtomicInteger()

    @Volatile private var session: RecordingSession? = null

    @Volatile private var released = false

    @Volatile private var authorization: CurrentResearchAuthorization? = null

    @Volatile private var owner: String? = null
    private val statsFlow = MutableStateFlow(RecordingStats())
    private val summaryFlow = MutableStateFlow<RecordingSummary?>(null)

    /** Throttled statistics of the current or the last recording. */
    val stats: StateFlow<RecordingStats> get() = statsFlow

    /** The summary of the last finished recording; the next recording does not clear it. */
    val lastSummary: StateFlow<RecordingSummary?> get() = summaryFlow

    /** Exact counters right now, bypassing the publication throttle. */
    fun snapshot(): RecordingStats = session?.let(::snapshotOf) ?: statsFlow.value

    val isRecording: Boolean get() = session?.accepting == true

    /**
     * How the running recording [recordingId] will end: its summary, or a failure of the
     * finalization itself. Null when that recording is no longer running.
     */
    internal fun completionOf(recordingId: UUID): Deferred<RecordingSummary>? = session?.takeIf { it.id == recordingId }?.done

    /** Output calls that timed out and have not returned yet. */
    val abandonedOutputs: Int get() = abandoned.get()

    /**
     * Starts a recording. [metadata] is a template: the engine assigns a new recording id and
     * the start times from its clocks. Research data needs a current, valid `RECORDING`
     * authorization now; the consent stored in the metadata is ignored. Synthetic, test and
     * clinical-care recordings need none. Transfer stays LOCAL_ONLY.
     */
    suspend fun start(
        metadata: RecordingMetadata,
        ownership: RecordingOwnership,
        sink: RecordingSink,
        currentAuthorization: CurrentResearchAuthorization? = null,
    ): StartResult {
        if (released) return StartResult.Rejected(StartRejection.ENGINE_RELEASED)
        if (abandoned.get() >= config.maxAbandonedOutputs) return StartResult.Rejected(StartRejection.OUTPUT_UNAVAILABLE)
        if (!busy.compareAndSet(false, true)) return StartResult.Rejected(StartRejection.ALREADY_RECORDING)
        var started = false
        try {
            authorization = currentAuthorization
            val startNanos = clock.monotonicNanos()
            val fresh = metadata.copy(recordingId = newRecordingId(), utcStartMillis = clock.utcMillis(), monotonicStartNanos = startNanos)
            authorizationDenial(fresh)?.let { return StartResult.Rejected(StartRejection.NOT_AUTHORIZED, it) }
            val lifecycle = RecordingLifecycle().moveTo(RecordingState.STARTING).moveTo(RecordingState.RECORDING)
            val record = RecordingRecord(fresh, ownership, lifecycle)
            val lane = laneFactory()
            val s = RecordingSession(record, sink, config.bufferCapacity, startNanos, decoderFor(fresh.recordingId), lane)
            s.lifecycle = lifecycle
            val opened =
                onLane(lane) {
                    sink.open(record)
                    sink.writeEvent(RecordingEvent(s.id, s.nextEventIndex.getAndIncrement(), RecordingEventType.RECORDING_STARTED, startNanos, fresh.utcStartMillis))
                }
            if (opened != SinkOutcome.OK) return StartResult.Rejected(StartRejection.SINK_OPEN_FAILED)
            s.eventsWritten.incrementAndGet()
            owner = ownership.ownerAccountRef
            s.consumer = engineScope.launch(lane, start = CoroutineStart.LAZY) { consume(s) }
            session = s
            started = true
            s.consumer.invokeOnCompletion { cause -> onConsumerEnded(s, cause) }
            s.consumer.start()
            // Authorization may have changed while the sink was opening.
            revalidateAuthorization()
            statsFlow.value = snapshotOf(s)
            return StartResult.Started(s.id)
        } finally {
            if (!started) {
                authorization = null
                busy.set(false)
            }
        }
    }

    /**
     * Hands one raw notification to the recorder. Never blocks, never throws for a full queue.
     * Only reserves an id, reads the clock, copies [payload] (the caller may reuse it at once)
     * and tries to enqueue it. Call it from one thread at a time, see the class comment.
     */
    fun submit(payload: ByteArray): SubmitResult {
        val s = session ?: return SubmitResult.REJECTED_NOT_RECORDING
        s.inFlight.incrementAndGet()
        if (s.activeSubmitters.incrementAndGet() > 1) s.concurrentSubmissions.incrementAndGet()
        try {
            if (!s.accepting) return SubmitResult.REJECTED_NOT_RECORDING
            val now = clock.monotonicNanos()
            val item = NotificationItem(s.nextPacketId.getAndIncrement(), now, payload.copyOf())
            s.queued.incrementAndGet()
            val sent = s.channel.trySend(item)
            if (sent.isClosed) {
                s.queued.decrementAndGet()
                return SubmitResult.REJECTED_NOT_RECORDING
            }
            s.received.incrementAndGet()
            val previous = s.lastReceiveNanos.getAndSet(now)
            if (previous >= 0) s.maxGapNanos.accumulateAndGet((now - previous).coerceAtLeast(0), ::maxOf)
            if (sent.isSuccess) {
                s.enqueued.incrementAndGet()
                s.maxQueueDepth.accumulateAndGet(s.queued.get(), ::maxOf)
                return SubmitResult.ACCEPTED
            }
            s.queued.decrementAndGet()
            s.bufferDrops.incrementAndGet()
            return SubmitResult.DROPPED_BUFFER_FULL
        } finally {
            s.activeSubmitters.decrementAndGet()
            s.inFlight.decrementAndGet()
        }
    }

    /**
     * Records a structured event with the engine's clocks. Returns false when nothing is
     * recording or the queue is full (counted in `eventsDropped`). Invalid argument combinations
     * throw like [RecordingEvent].
     */
    fun recordEvent(
        type: RecordingEventType,
        repetitionIndex: Int? = null,
        reason: EventReason? = null,
        newSource: Source? = null,
        newAssistance: Assistance? = null,
        calibrationRef: OpaqueRef? = null,
    ): Boolean {
        val s = session ?: return false
        s.inFlight.incrementAndGet()
        try {
            if (!s.accepting) return false
            val event = RecordingEvent(s.id, s.nextEventIndex.getAndIncrement(), type, clock.monotonicNanos(), clock.utcMillis(), repetitionIndex, reason, newSource, newAssistance, calibrationRef)
            s.queued.incrementAndGet()
            if (!s.channel.trySend(EventItem(event)).isSuccess) {
                s.queued.decrementAndGet()
                s.eventsDropped.incrementAndGet()
                return false
            }
            if (type == RecordingEventType.SENSOR_DISCONNECTED) s.disconnections.incrementAndGet()
            return true
        } finally {
            s.inFlight.decrementAndGet()
        }
    }

    /**
     * Supplies the authorization in force now. Never blocks and does no I/O. If it no longer
     * allows the running research recording, collection ends by itself and the recording
     * finishes INTERRUPTED with the sink closed, without any further call. Call it whenever
     * consent changes; the stored value is cleared when the recording ends.
     *
     * What happens at the moment of loss, by where a packet is:
     * - **Not yet accepted:** rejected, the gate closes at once.
     * - **Waiting in the queue:** discarded, never written; counted in `discarded` and
     *   `unprocessed`.
     * - **Being decoded:** its result is dropped, nothing is counted or written; same counting.
     * - **During a sink write that already started:** the write is not undone and not
     *   interrupted. A blocking write may finish, and then that packet counts as written. The
     *   engine only guarantees that no *new* write starts afterwards, so a packet can end up
     *   written without its decoded sample.
     * - **While stopping:** the stop becomes an interruption; the rest of the queue is
     *   discarded.
     * The check is not atomic with a write starting, so a write that began in the instant of
     * the change may still happen. Data written before the loss stays in the sink.
     */
    fun updateAuthorization(current: CurrentResearchAuthorization?) {
        authorization = current
        revalidateAuthorization()
    }

    /** Re-checks the stored authorization against the clock, for expiry. Also runs for every packet. */
    fun revalidateAuthorization() {
        val s = session ?: return
        if (s.revocation.get() != null) return
        val denial = authorizationDenial(s.record.metadata) ?: return
        if (!s.revocation.compareAndSet(null, denial)) return
        s.discarding = true
        s.closeGate(clock.monotonicNanos())
        val reason = if (denial == DenyReason.AUTHORIZATION_EXPIRED) EventReason.AUTHORIZATION_EXPIRED else EventReason.AUTHORIZATION_WITHDRAWN
        requestFinish(s, End.INTERRUPT, reason, drain = false)
    }

    /** Ends the recording if the signed-in account is no longer the recording's owner. Data already accepted is kept. */
    fun ownerChanged(currentOwnerAccountRef: String?) {
        val s = session ?: return
        if (currentOwnerAccountRef == owner) return
        s.closeGate(clock.monotonicNanos())
        requestFinish(s, End.INTERRUPT, EventReason.ACCOUNT_CHANGED, drain = true)
    }

    /**
     * Stops gracefully: no new notifications, drains what was accepted, finalizes statistics,
     * closes the sink and returns the summary. Returns null when nothing is recording. A
     * concurrent or later call during finalization gets the same summary. If the caller is
     * cancelled, finalization still completes.
     */
    suspend fun stop(): RecordingSummary? = session?.let { finish(it, End.STOP, null, drain = true) }

    /** Ends the recording as INTERRUPTED with [reason], keeping every accepted packet. */
    suspend fun interrupt(reason: EventReason = EventReason.USER_REQUEST): RecordingSummary? = session?.let { finish(it, End.INTERRUPT, reason, drain = true) }

    /** Interrupts any recording, then stops the engine's coroutines. The engine cannot start again. */
    suspend fun release() {
        released = true
        interrupt(EventReason.USER_REQUEST)
        job.cancel()
        cleanupScope.coroutineContext[Job]?.cancel()
    }

    private enum class End { STOP, INTERRUPT }

    private enum class SinkOutcome { OK, FAILED, TIMED_OUT }

    private fun authorizationDenial(metadata: RecordingMetadata): DenyReason? {
        if (metadata.origin != DataOrigin.AUTHORIZED_RESEARCH) return null
        val request = ResearchOperationRequest(metadata, ResearchOperation.RECORD_RESEARCH, clock.utcMillis(), authorization)
        return (ResearchTransferPolicy.evaluate(request) as? PolicyDecision.Deny)?.reason
    }

    private suspend fun consume(s: RecordingSession) {
        try {
            for (item in s.channel) {
                s.queued.decrementAndGet()
                revalidateAuthorization()
                if (s.discarding) {
                    if (item is EventItem) s.eventsDropped.incrementAndGet() else s.discarded.incrementAndGet()
                    continue
                }
                when (item) {
                    is NotificationItem -> process(s, item)
                    is EventItem -> write(s) { s.sink.writeEvent(item.event) }?.let { s.eventsWritten.incrementAndGet() }
                }
                publishIfDue(s)
            }
            s.consumerNormal = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Anything not handled per item: the recording cannot continue; finalization reports FAILED.
            s.consumerError = true
        }
    }

    /** The consumer ended. If the queue was not simply drained, finalize without waiting for a caller. */
    private fun onConsumerEnded(
        s: RecordingSession,
        cause: Throwable?,
    ) {
        if (s.consumerNormal) return
        s.closeGate(clock.monotonicNanos())
        if (cause is CancellationException && !s.consumerError) {
            requestFinish(s, End.INTERRUPT, EventReason.SCOPE_CANCELLED, drain = true)
        } else {
            requestFinish(s, End.STOP, null, drain = true)
        }
    }

    private suspend fun process(
        s: RecordingSession,
        item: NotificationItem,
    ) {
        val result =
            try {
                s.decoder.decode(item.packetId, item.atNanos, item.payload)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                s.processingErrors.incrementAndGet()
                return
            }
        // Authorization may have been lost while decoding: then nothing is counted or written.
        revalidateAuthorization()
        if (s.discarding) {
            s.discarded.incrementAndGet()
            return
        }
        when (result) {
            is DecodeResult.Decoded -> {
                s.decoded.incrementAndGet()
                val normalized = result.sample.normalized
                if (normalized.upper != null) s.upperReadings.incrementAndGet()
                if (normalized.forearm != null) s.forearmReadings.incrementAndGet()
                if (normalized.upper != null && normalized.forearm != null) s.bothSensorFrames.incrementAndGet()
                if (write(s) { s.sink.writePacket(result.packet) } != null) s.packetsWritten.incrementAndGet()
                // The packet write may have been in progress when authorization was lost or output failed.
                if (!s.discarding && write(s) { s.sink.writeSample(result.sample) } != null) s.samplesWritten.incrementAndGet()
            }
            is DecodeResult.Malformed -> {
                s.malformed.incrementAndGet()
                if (write(s) { s.sink.writePacket(result.packet) } != null) s.packetsWritten.incrementAndGet()
            }
            is DecodeResult.Inconsistent -> {
                s.inconsistent.incrementAndGet()
                if (write(s) { s.sink.writePacket(result.packet) } != null) s.packetsWritten.incrementAndGet()
            }
        }
    }

    /** Runs a sink write. On failure: counts it, stops further output and ends the recording as FAILED. Returns Unit on success. */
    private suspend fun write(
        s: RecordingSession,
        block: suspend () -> Unit,
    ): Unit? {
        try {
            block()
            return Unit
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            s.outputErrors.incrementAndGet()
            s.outputFailed = true
            s.discarding = true
            s.closeGate(clock.monotonicNanos())
            requestFinish(s, End.STOP, null, drain = true)
            return null
        }
    }

    /**
     * The only entry to finalization. The first request for a session wins and starts the work
     * in the cleanup scope; later requests do nothing. Never blocks and never joins the caller.
     */
    private fun requestFinish(
        s: RecordingSession,
        end: End,
        reason: EventReason?,
        drain: Boolean,
    ) {
        if (!s.finishing.compareAndSet(false, true)) return
        cleanupScope.launch {
            try {
                doFinish(s, end, reason, drain)
            } catch (e: Throwable) {
                // Nothing more is taken or processed; an unfinished sink keeps its incomplete marker.
                s.accepting = false
                s.discarding = true
                s.channel.close()
                s.consumer.cancel()
                if (session === s) session = null
                authorization = null
                owner = null
                busy.set(false)
                s.done.completeExceptionally(e)
            }
        }
    }

    private suspend fun finish(
        s: RecordingSession,
        end: End,
        reason: EventReason?,
        drain: Boolean,
    ): RecordingSummary {
        requestFinish(s, end, reason, drain)
        return s.done.await()
    }

    private suspend fun doFinish(
        s: RecordingSession,
        end: End,
        reason: EventReason?,
        drain: Boolean,
    ) {
        s.closeGate(clock.monotonicNanos())
        if (end == End.STOP) s.lifecycle = s.lifecycle.moveTo(RecordingState.STOPPING)
        statsFlow.value = snapshotOf(s)
        if (!drain) s.discarding = true

        // 1. Wait for submissions past the gate, close the queue, let the consumer drain: one limit.
        val drained =
            withTimeoutOrNull(config.drainTimeoutMillis) {
                while (s.inFlight.get() > 0) yield()
                s.channel.close()
                s.consumer.join()
            }
        var consumerStopped = drained != null
        if (!consumerStopped) {
            s.channel.close()
            s.consumer.cancel()
            consumerStopped = withTimeoutOrNull(config.sinkTimeoutMillis) { s.consumer.join() } != null
            if (!consumerStopped) abandon(s.consumer)
        }
        val timedOut = drained == null

        // 2. Decide how it ended. Authorization lost, or a parent scope cancelled, turns a stop into an interruption.
        val revoked = s.revocation.get()
        val cancelledFromOutside = consumerStopped && !timedOut && !s.consumerNormal && !s.consumerError && !s.outputFailed
        var kind = end
        var why = reason
        if (revoked != null) {
            kind = End.INTERRUPT
            why = if (revoked == DenyReason.AUTHORIZATION_EXPIRED) EventReason.AUTHORIZATION_EXPIRED else EventReason.AUTHORIZATION_WITHDRAWN
        } else if (cancelledFromOutside) {
            kind = End.INTERRUPT
            why = EventReason.SCOPE_CANCELLED
        }
        if (!consumerStopped) markOutputLost(s) // the consumer may still be inside the sink: finalization cannot be verified

        // 3. Closing event and sink close, only while the sink is known to be idle and answering.
        var sinkResponsive = consumerStopped
        if (sinkResponsive && !s.outputFailed) {
            val type =
                when {
                    failed(s, timedOut) -> RecordingEventType.RECORDING_FAILED
                    kind == End.INTERRUPT -> RecordingEventType.RECORDING_INTERRUPTED
                    else -> RecordingEventType.RECORDING_STOPPED
                }
            val closing = RecordingEvent(s.id, s.nextEventIndex.getAndIncrement(), type, clock.monotonicNanos(), clock.utcMillis(), reason = if (type == RecordingEventType.RECORDING_STOPPED) null else why ?: failureReasonOf(s))
            when (onLane(s.lane) { s.sink.writeEvent(closing) }) {
                SinkOutcome.OK -> s.eventsWritten.incrementAndGet()
                SinkOutcome.FAILED -> markOutputLost(s)
                SinkOutcome.TIMED_OUT -> {
                    markOutputLost(s)
                    sinkResponsive = false
                }
            }
        }
        var summary = summarize(s, kind, why, failed(s, timedOut))
        if (sinkResponsive) {
            if (onLane(s.lane, config.closeTimeoutMillis) { s.sink.close(summary) } != SinkOutcome.OK) {
                markOutputLost(s)
                summary = summarize(s, kind, why, failed = true)
            }
        }

        // 4. Publish, then free the engine. A new recording starts from nothing.
        summaryFlow.value = summary
        statsFlow.value = summary.stats
        authorization = null
        owner = null
        session = null
        busy.set(false)
        s.done.complete(summary)
    }

    private fun failed(
        s: RecordingSession,
        timedOut: Boolean,
    ) = timedOut || s.consumerError || s.outputFailed

    private fun failureReasonOf(s: RecordingSession) = if (s.outputFailed) EventReason.OUTPUT_ERROR else EventReason.INTERNAL_ERROR

    private fun markOutputLost(s: RecordingSession) {
        s.outputErrors.incrementAndGet()
        s.outputFailed = true
    }

    /**
     * Runs one sink call on the output lane and waits for it with a time limit. The caller only
     * suspends, so a call that never returns cannot block it. A timed-out call is cancelled
     * and, if it still runs, counted as abandoned.
     */
    private suspend fun onLane(
        lane: CoroutineDispatcher,
        timeoutMillis: Long = config.sinkTimeoutMillis,
        block: suspend () -> Unit,
    ): SinkOutcome {
        val work = cleanupScope.async(lane) { block() }
        try {
            val ok =
                withTimeoutOrNull(timeoutMillis) {
                    try {
                        work.await()
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                }
            if (ok != null) return if (ok) SinkOutcome.OK else SinkOutcome.FAILED
            abandon(work)
            return SinkOutcome.TIMED_OUT
        } catch (e: CancellationException) {
            work.cancel()
            throw e
        }
    }

    /** Cancels [work] and counts it as abandoned until it really ends. */
    private fun abandon(work: Job) {
        abandoned.incrementAndGet()
        work.invokeOnCompletion { abandoned.decrementAndGet() }
        work.cancel()
    }

    private fun summarize(
        s: RecordingSession,
        end: End,
        reason: EventReason?,
        failed: Boolean,
    ): RecordingSummary {
        val endNanos = s.endNanos.get()
        var lifecycle = s.lifecycle
        if (end == End.INTERRUPT) {
            lifecycle = lifecycle.moveTo(RecordingState.INTERRUPTED, interruption = InterruptionInfo(reason ?: EventReason.UNKNOWN, endNanos, clock.utcMillis()))
        }
        lifecycle =
            when {
                failed -> lifecycle.moveTo(RecordingState.FAILED, failureReason = failureReasonOf(s))
                end == End.STOP -> lifecycle.moveTo(RecordingState.COMPLETED)
                else -> lifecycle
            }
        val stats = snapshotOf(s, lifecycle)
        val record = s.record.copy(lifecycle = lifecycle, transfer = RecordingTransfer.LOCAL)
        return RecordingSummary(record, stats, qualityOf(stats))
    }

    private fun qualityOf(stats: RecordingStats): RecordingQuality {
        val reasons =
            buildSet {
                if (stats.bufferDrops > 0) add(QualityFailureReason.BUFFER_DROPS)
                if (stats.outputErrors > 0) add(QualityFailureReason.WRITE_ERRORS)
                if (stats.processingErrors > 0) add(QualityFailureReason.PROCESSING_ERRORS)
                if (stats.unprocessed > 0) add(QualityFailureReason.UNPROCESSED_NOTIFICATIONS)
                if (stats.lifecycle.state == RecordingState.INTERRUPTED || stats.lifecycle.interruption != null) add(QualityFailureReason.INTERRUPTED)
                if (stats.lifecycle.state == RecordingState.FAILED && isEmpty()) add(QualityFailureReason.ENGINE_FAILURE)
            }
        return RecordingQuality(
            receivedNotifications = stats.received,
            validPackets = stats.decoded + stats.inconsistent,
            invalidPackets = stats.malformed,
            decodedFrames = stats.decoded,
            upperReadings = stats.upperReadings,
            forearmReadings = stats.forearmReadings,
            bothSensorFrames = stats.bothSensorFrames,
            bufferDrops = stats.bufferDrops,
            fileWriteErrors = stats.outputErrors,
            disconnections = stats.disconnections,
            undecodedNotifications = stats.bufferDrops + stats.processingErrors + stats.unprocessed,
            durationNanos = stats.durationNanos,
            maxReceiveGapNanos = stats.maxReceiveGapNanos,
            completion =
            when (stats.lifecycle.state) {
                RecordingState.COMPLETED -> CompletionStatus.COMPLETE
                RecordingState.INTERRUPTED -> CompletionStatus.INTERRUPTED
                else -> CompletionStatus.FAILED
            },
            qualityStatus = if (reasons.isEmpty()) QualityStatus.NOT_ASSESSED else QualityStatus.REJECTED,
            failureReasons = reasons,
        )
    }

    private fun publishIfDue(s: RecordingSession) {
        val now = clock.monotonicNanos()
        if (s.lastPublishNanos == Long.MIN_VALUE || now - s.lastPublishNanos >= config.statsIntervalNanos) {
            s.lastPublishNanos = now
            statsFlow.value = snapshotOf(s)
        }
    }

    private fun snapshotOf(
        s: RecordingSession,
        lifecycle: RecordingLifecycle = s.lifecycle,
    ): RecordingStats {
        val end = s.endNanos.get().let { if (it >= 0) it else clock.monotonicNanos() }
        return RecordingStats(
            recordingId = s.id,
            lifecycle = lifecycle,
            received = s.received.get(),
            enqueued = s.enqueued.get(),
            bufferDrops = s.bufferDrops.get(),
            decoded = s.decoded.get(),
            malformed = s.malformed.get(),
            inconsistent = s.inconsistent.get(),
            processingErrors = s.processingErrors.get(),
            outputErrors = s.outputErrors.get(),
            packetsWritten = s.packetsWritten.get(),
            samplesWritten = s.samplesWritten.get(),
            eventsWritten = s.eventsWritten.get(),
            eventsDropped = s.eventsDropped.get(),
            discarded = s.discarded.get(),
            concurrentSubmissions = s.concurrentSubmissions.get(),
            upperReadings = s.upperReadings.get(),
            forearmReadings = s.forearmReadings.get(),
            bothSensorFrames = s.bothSensorFrames.get(),
            disconnections = s.disconnections.get(),
            maxQueueDepth = s.maxQueueDepth.get(),
            maxReceiveGapNanos = s.maxGapNanos.get().takeIf { it >= 0 },
            durationNanos = (end - s.startNanos).coerceAtLeast(0),
        )
    }
}

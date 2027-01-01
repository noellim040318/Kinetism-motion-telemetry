package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.RawSensorConnection
import com.kinetism.sensor.RawSensorTap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Proof of one successful start. Only it can stop, interrupt or annotate that recording. */
class RecordingHandle internal constructor(
    val recordingId: UUID,
)

/**
 * One connection of a sensor source, from [RecordingController.sourceConnected]. Whatever feeds
 * raw bytes keeps the token of its own connection, so a late callback from an earlier connection
 * is refused even when the source is the same again.
 */
class SourceToken internal constructor(
    val source: Source,
)

sealed interface RecordingStartResult {
    data class Started(
        val handle: RecordingHandle,
    ) : RecordingStartResult

    data class Rejected(
        val reason: RecordingRejection,
    ) : RecordingStartResult
}

enum class ControllerPhase {
    IDLE,
    STARTING,
    ACTIVE,
    FINALIZING,
}

/** How one recording ended. Quality is judged by the engine, apart from the controller's phase. */
data class RecordingOutcome(
    val recordingId: UUID,
    val state: RecordingState,
    val quality: RecordingQuality?,
    /** Why it was interrupted or failed. */
    val reason: EventReason?,
    /** Times two threads fed raw data at once, which the single-producer contract forbids. */
    val producerViolations: Int = 0,
    /**
     * Times raw data could not be handed to this recording. It never reached the recorder, so no
     * counter in [stats] or in the files includes it.
     */
    val inputFailures: Int = 0,
    /** Final counters; null when the engine could not produce them. */
    val stats: RecordingStats? = null,
    /** What this recording was started as. */
    val source: Source = Source.NONE,
    val origin: DataOrigin? = null,
    val movement: Movement? = null,
) {
    val succeeded: Boolean get() = state == RecordingState.COMPLETED
}

/** What may be shown about the recorder. It holds no account, participant or credential. */
data class RecordingControllerState(
    val phase: ControllerPhase = ControllerPhase.IDLE,
    val engineeringScope: EngineeringScope? = null,
    val activeSource: Source = Source.NONE,
    val recordingId: UUID? = null,
    /** The movement chosen for the starting or running recording. */
    val movement: Movement? = null,
    /** The recording clock's time when the running recording started. */
    val startedAtNanos: Long? = null,
    val lastOutcome: RecordingOutcome? = null,
    /** [lastOutcome] belongs to an earlier sign-in and must not be shown to this one. */
    val lastOutcomeWithdrawn: Boolean = false,
    val lastRejection: RecordingRejection? = null,
)

/** Feeds this recorder from a sensor hub: a source token of its own for every connection. */
fun RecordingController.rawTap(): RawSensorTap = RawSensorTap { source ->
    val token = sourceConnected(source)
    object : RawSensorConnection {
        override fun notification(bytes: ByteArray) {
            onRaw(token, bytes)
        }

        override fun replaced(next: Source) = sourceReplaced(token, next)

        override fun lost() = sourceLost(token)

        override fun failed() = reportInputFailure(token)
    }
}

/**
 * The application's one recorder: it decides whether a recording may run, owns the
 * [RecordingEngine] and protects it from changes of account, source or foreground, including
 * those that happen while a recording is still starting. It starts nothing by itself and is
 * disabled until [enableEngineering] succeeds.
 *
 * The owner of this object reports [updateOwner], [sourceConnected] and [setForeground]. Until
 * then there is no owner, no source and no foreground, so every start is refused.
 *
 * **Threads.** Every method except [start], [stop] and [dispose] returns at once and may be
 * called from the main thread. The internal lock guards memory only and is never held across a
 * suspension or any I/O. [onRaw] has one producer: the thread that delivers sensor data.
 */
class RecordingController(
    parentScope: CoroutineScope,
    private val policy: RecordingPolicy,
    private val appVersion: String,
    private val newSink: () -> RecordingSink,
    private val clock: RecordingClock,
    newRecordingId: () -> UUID = UUID::randomUUID,
    laneFactory: () -> CoroutineDispatcher = { Dispatchers.IO.limitedParallelism(1) },
) {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val engine = RecordingEngine(scope, clock, ENGINE_CONFIG, newRecordingId, laneFactory = laneFactory)

    /** One start attempt and, if it succeeds, its recording. */
    private class Session(
        val request: EngineeringRecordingRequest,
        val owner: RecordingOwner,
        val ownerGeneration: Long,
        val token: SourceToken,
        val violationsBefore: Int,
    ) {
        /** Set once, by the first thing that ends this session before it is finished. */
        var invalidation: EventReason? = null
        var handle: RecordingHandle? = null
        var inputFailures = 0

        /** Null when the start never produced a recording. */
        val ended = CompletableDeferred<RecordingOutcome?>()
    }

    private val lock = Any()
    private var current: Session? = null
    private var owner: RecordingOwner? = null
    private var ownerGeneration = 0L
    private var token = SourceToken(Source.NONE)
    private var foreground = false
    private var disposed = false

    private val rawEntrants = AtomicInteger()
    private val rawViolations = AtomicInteger()

    private val mutableState = MutableStateFlow(RecordingControllerState())
    val state: StateFlow<RecordingControllerState> = mutableState.asStateFlow()

    /** Live counters of the current or last recording. */
    val stats: StateFlow<RecordingStats> get() = engine.stats

    /**
     * The counters as they are now. [stats] is published only as data flows, so in a silence it
     * can be from before the last notification was decoded.
     */
    fun snapshot(): RecordingStats = engine.snapshot()

    /** Times two threads were inside [onRaw] at once, over this controller's life. */
    val producerViolations: Int get() = rawViolations.get()

    // ---- What the application reports

    /** Allows engineering recordings of [scope] for the current owner. False in a release build or without a demo account. */
    fun enableEngineering(scope: EngineeringScope): Boolean {
        synchronized(lock) {
            if (disposed || !policy.allowsEngineering || owner?.isDemo != true) return false
            val previous = mutableState.value.engineeringScope
            if (previous != null && previous != scope) invalidate(EventReason.USER_REQUEST)
            mutableState.value = mutableState.value.copy(engineeringScope = scope)
            return true
        }
    }

    fun disableEngineering() = synchronized(lock) {
        mutableState.value = mutableState.value.copy(engineeringScope = null)
        invalidate(EventReason.USER_REQUEST)
    }

    /**
     * The signed-in account, or null when signed out. Any change ends the recording or pending
     * start and withdraws the enablement. Signing out and in again is two changes.
     */
    fun updateOwner(newOwner: RecordingOwner?) {
        synchronized(lock) {
            if (newOwner == owner) return
            owner = newOwner
            ownerGeneration++
            mutableState.value = mutableState.value.copy(engineeringScope = null, lastOutcomeWithdrawn = true, lastRejection = null)
            invalidate(EventReason.ACCOUNT_CHANGED)
        }
    }

    fun invalidateOwner() = updateOwner(null)

    /**
     * A new connection of [source]: call once per connection, including a restart of the same
     * source and every reconnection of a dropped link. It ends the recording of the previous
     * connection; nothing resumes it.
     */
    fun sourceConnected(source: Source): SourceToken = synchronized(lock) {
        token = SourceToken(source)
        val session = current
        if (session != null && source != Source.NONE && mutableState.value.phase == ControllerPhase.ACTIVE) {
            engine.recordEvent(RecordingEventType.SOURCE_CHANGED, newSource = source)
        }
        mutableState.value = mutableState.value.copy(activeSource = source)
        invalidate(EventReason.SENSOR_LOST)
        token
    }

    fun invalidateSource() {
        sourceConnected(Source.NONE)
    }

    /**
     * The source of [from] is being switched to [next]: notes the change in its recording while
     * that still accepts events, then interrupts it without waiting for the files. Ignored when
     * [from] is no longer the current connection.
     */
    fun sourceReplaced(
        from: SourceToken,
        next: Source,
    ): Unit = synchronized(lock) {
        if (from !== token) return
        if (next != Source.NONE && next != from.source && mutableState.value.phase == ControllerPhase.ACTIVE) {
            engine.recordEvent(RecordingEventType.SOURCE_CHANGED, newSource = next)
        }
        token = SourceToken(Source.NONE)
        mutableState.value = mutableState.value.copy(activeSource = Source.NONE)
        invalidate(EventReason.SENSOR_LOST)
    }

    /**
     * The link of [from] dropped: notes the disconnection and interrupts its recording without
     * waiting for the files. Ignored when [from] is no longer the current connection.
     */
    fun sourceLost(from: SourceToken): Unit = synchronized(lock) {
        if (from !== token) return
        if (mutableState.value.phase == ControllerPhase.ACTIVE) engine.recordEvent(RecordingEventType.SENSOR_DISCONNECTED)
        token = SourceToken(Source.NONE)
        mutableState.value = mutableState.value.copy(activeSource = Source.NONE)
        invalidate(EventReason.SENSOR_LOST)
    }

    /**
     * Raw data of [from] could not be handed over, so its recording cannot be accounted for: it
     * ends as interrupted and never as completed.
     */
    fun reportInputFailure(from: SourceToken): Unit = synchronized(lock) {
        if (from !== token) return
        val session = current ?: return
        // A recording already being finalized takes no more data, so it lost nothing.
        if (mutableState.value.phase == ControllerPhase.FINALIZING) return
        session.inputFailures++
        invalidate(EventReason.INTERNAL_ERROR)
    }

    fun setForeground(isForeground: Boolean) = synchronized(lock) {
        foreground = isForeground
        if (!isForeground) invalidate(EventReason.APP_BACKGROUNDED)
    }

    // ---- Recording

    /** Starts an engineering recording. Cancelling the caller cancels the recording too. */
    suspend fun start(request: EngineeringRecordingRequest): RecordingStartResult {
        val session =
            synchronized(lock) {
                val refusal =
                    when {
                        disposed -> RecordingRejection.DISPOSED
                        current != null -> RecordingRejection.BUSY
                        else -> policy.refusal(request, mutableState.value.engineeringScope, owner, foreground, token.source)
                    }
                if (refusal != null) return reject(refusal)
                // Registered before the engine is called, so every later change finds it.
                Session(request, checkNotNull(owner), ownerGeneration, token, rawViolations.get()).also {
                    current = it
                    mutableState.value = mutableState.value.copy(phase = ControllerPhase.STARTING, recordingId = null, movement = request.movement, lastRejection = null)
                }
            }
        // In the controller's scope: a cancelled caller must not abandon a half-opened sink.
        val work = scope.async { open(session) }
        try {
            return work.await()
        } catch (e: CancellationException) {
            synchronized(lock) { if (current === session) end(session, EventReason.USER_REQUEST) }
            throw e
        }
    }

    private suspend fun open(session: Session): RecordingStartResult {
        val result =
            try {
                engine.start(metadata(session), ownership(session.owner), newSink())
            } catch (e: CancellationException) {
                synchronized(lock) { abandonStart(session) }
                throw e
            } catch (_: Exception) {
                StartResult.Rejected(StartRejection.SINK_OPEN_FAILED)
            }
        return synchronized(lock) {
            when (result) {
                is StartResult.Rejected -> {
                    abandonStart(session)
                    reject(rejectionFor(result.reason))
                }

                is StartResult.Started -> {
                    val handle = RecordingHandle(result.recordingId)
                    session.handle = handle
                    watch(session, handle.recordingId)
                    val invalid = session.invalidation ?: revalidate(session)
                    if (invalid != null) {
                        finalize(session, invalid)
                        reject(RecordingRejection.START_INVALIDATED)
                    } else {
                        // The engine may have ended it already; the watcher then settles it.
                        if (current === session) {
                            mutableState.value = mutableState.value.copy(phase = ControllerPhase.ACTIVE, recordingId = handle.recordingId, startedAtNanos = clock.monotonicNanos())
                        }
                        RecordingStartResult.Started(handle)
                    }
                }
            }
        }
    }

    /** A second check of everything the start depended on. Call with the lock held. */
    private fun revalidate(session: Session): EventReason? = when {
        session.ownerGeneration != ownerGeneration || session.owner != owner -> EventReason.ACCOUNT_CHANGED
        session.token !== token -> EventReason.SENSOR_LOST
        !foreground -> EventReason.APP_BACKGROUNDED
        disposed || policy.refusal(session.request, mutableState.value.engineeringScope, owner, foreground, token.source) != null -> EventReason.USER_REQUEST
        else -> null
    }

    /**
     * Hands over one raw notification of the connection [from]. Never blocks on I/O, parses
     * nothing and starts no coroutine; the engine copies [payload].
     */
    fun onRaw(
        from: SourceToken,
        payload: ByteArray,
    ): SubmitResult {
        if (rawEntrants.incrementAndGet() > 1) rawViolations.incrementAndGet()
        try {
            // Submitting under the lock means nothing can invalidate or replace the session in between.
            return synchronized(lock) {
                val session = current
                if (session == null || mutableState.value.phase != ControllerPhase.ACTIVE || from !== token || session.token !== from) {
                    SubmitResult.REJECTED_NOT_RECORDING
                } else {
                    engine.submit(payload)
                }
            }
        } finally {
            rawEntrants.decrementAndGet()
        }
    }

    /**
     * Adds an exercise or sensor-link event to [handle]'s recording. False when the handle is not
     * the running one, the type is the engine's own, or the repetition index does not fit.
     */
    fun recordEvent(
        handle: RecordingHandle,
        type: RecordingEventType,
        repetitionIndex: Int? = null,
    ): Boolean {
        val repetition = type == RecordingEventType.REPETITION_STARTED || type == RecordingEventType.REPETITION_COMPLETED
        if (type !in CALLER_EVENTS || repetition != (repetitionIndex != null) || (repetitionIndex ?: 0) < 0) return false
        return synchronized(lock) { isActive(handle) && engine.recordEvent(type, repetitionIndex) }
    }

    /** Completes [handle]'s recording and waits for its outcome. Null for any other handle. */
    suspend fun stop(handle: RecordingHandle): RecordingOutcome? {
        val session =
            synchronized(lock) {
                val session = current?.takeIf { it.handle === handle } ?: return null
                if (mutableState.value.phase == ControllerPhase.ACTIVE) finalize(session, null)
                session
            }
        return session.ended.await()
    }

    /** Ends [handle]'s recording as interrupted, without waiting. False for any other handle. */
    fun interrupt(
        handle: RecordingHandle,
        reason: EventReason = EventReason.USER_REQUEST,
    ): Boolean = synchronized(lock) {
        isActive(handle).also { if (it) invalidate(reason) }
    }

    /** Ends whatever is starting or running, without waiting. */
    fun interrupt(reason: EventReason = EventReason.USER_REQUEST) = synchronized(lock) { invalidate(reason) }

    /** Cancels a start that has not finished. A running recording is not touched. */
    fun cancelPendingStart() = synchronized(lock) {
        if (mutableState.value.phase == ControllerPhase.STARTING) invalidate(EventReason.USER_REQUEST)
    }

    /** Final: interrupts, waits for the files to be closed and releases the engine. */
    suspend fun dispose() {
        val session =
            synchronized(lock) {
                disposed = true
                mutableState.value = mutableState.value.copy(engineeringScope = null)
                invalidate(EventReason.USER_REQUEST)
                current
            }
        session?.ended?.await()
        engine.release()
        job.cancel()
    }

    // ---- Internals. The functions below are called with the lock held, except settle.

    private fun isActive(handle: RecordingHandle) = current?.handle === handle && mutableState.value.phase == ControllerPhase.ACTIVE

    private fun invalidate(reason: EventReason) {
        current?.let { end(it, reason) }
    }

    private fun end(
        session: Session,
        reason: EventReason,
    ) {
        if (session.invalidation == null) session.invalidation = reason
        // A pending start is finalized when the engine returns; a finalizing one already is.
        if (mutableState.value.phase == ControllerPhase.ACTIVE) finalize(session, reason)
    }

    /** Stops (no [reason]) or interrupts the engine's recording without making the caller wait. */
    private fun finalize(
        session: Session,
        reason: EventReason?,
    ) {
        mutableState.value = mutableState.value.copy(phase = ControllerPhase.FINALIZING, recordingId = session.handle?.recordingId)
        // Undispatched: the engine takes the request before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val summary = orNull { if (reason == null) engine.stop() else engine.interrupt(reason) }
            // Null: the engine had already finished by itself, or could not finalize.
            settle(session, summary ?: lastSummaryOf(session.handle?.recordingId))
        }
    }

    /** Settles [session] however the engine ends it, also by itself and also when finalizing fails. */
    private fun watch(
        session: Session,
        recordingId: UUID,
    ) {
        val completion = engine.completionOf(recordingId)
        // Undispatched: a recording that has already ended is settled before this returns.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val summary = if (completion != null) orNull { completion.await() } else lastSummaryOf(recordingId)
            settle(session, summary)
        }
    }

    private fun lastSummaryOf(recordingId: UUID?) = engine.lastSummary.value?.takeIf { it.recordingId == recordingId }

    /** A failed finalization is an outcome, not a crash. Cancellation of this scope still cancels. */
    private suspend fun <T> orNull(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Throwable) {
        null
    }

    private fun settle(
        session: Session,
        summary: RecordingSummary?,
    ) = synchronized(lock) {
        // A late end of an earlier recording must not overwrite a newer one.
        if (current !== session) return@synchronized
        val lifecycle = summary?.record?.lifecycle
        val outcome =
            session.handle?.let {
                RecordingOutcome(
                    recordingId = it.recordingId,
                    state = lifecycle?.state ?: RecordingState.FAILED,
                    quality = summary?.quality,
                    reason = if (summary == null) EventReason.INTERNAL_ERROR else lifecycle?.failureReason ?: lifecycle?.interruption?.reason,
                    producerViolations = rawViolations.get() - session.violationsBefore,
                    stats = summary?.stats,
                    inputFailures = session.inputFailures,
                    source = session.request.source,
                    origin = policy.originFor(session.request.source),
                    movement = session.request.movement,
                )
            }
        current = null
        mutableState.value = mutableState.value.copy(phase = ControllerPhase.IDLE, recordingId = null, startedAtNanos = null, lastOutcome = outcome, lastOutcomeWithdrawn = session.ownerGeneration != ownerGeneration)
        session.ended.complete(outcome)
        Unit
    }

    private fun abandonStart(session: Session) {
        if (current !== session) return
        current = null
        mutableState.value = mutableState.value.copy(phase = ControllerPhase.IDLE, recordingId = null)
        session.ended.complete(null)
    }

    private fun reject(reason: RecordingRejection): RecordingStartResult {
        mutableState.value = mutableState.value.copy(lastRejection = reason)
        return RecordingStartResult.Rejected(reason)
    }

    private fun rejectionFor(reason: StartRejection) = when (reason) {
        StartRejection.ALREADY_RECORDING -> RecordingRejection.BUSY
        StartRejection.NOT_AUTHORIZED -> RecordingRejection.RESEARCH_NOT_AVAILABLE
        StartRejection.SINK_OPEN_FAILED -> RecordingRejection.SINK_OPEN_FAILED
        StartRejection.OUTPUT_UNAVAILABLE -> RecordingRejection.OUTPUT_UNAVAILABLE
        StartRejection.ENGINE_RELEASED -> RecordingRejection.DISPOSED
    }

    /** Id and start times are replaced by the engine. Participant, consent, assessment and calibration stay empty. */
    private fun metadata(session: Session) = RecordingMetadata(
        recordingId = UUID(0, 0),
        parentSessionId = session.request.parentSessionId,
        trigger = RecordingTrigger.MANUAL_RESEARCH,
        origin = policy.originFor(session.request.source),
        sensorSource = session.request.source,
        purpose = RecordingPurpose.ENGINEERING,
        movement = session.request.movement,
        side = session.request.side,
        utcStartMillis = 0,
        monotonicStartNanos = 0,
        appVersion = OpaqueRef(appVersion),
    )

    /** Demo and real accounts never share an owner directory. Transfer stays LOCAL_ONLY in the engine. */
    private fun ownership(owner: RecordingOwner) = RecordingOwnership(if (owner.isDemo) "demo:${owner.accountRef}" else owner.accountRef)

    companion object {
        /** A file sink reads everything back when it closes, so `close` gets longer than a write. */
        val ENGINE_CONFIG = RecordingEngineConfig(closeTimeoutMillis = FileRecordingSink.CLOSE_TIMEOUT_MILLIS)

        private val CALLER_EVENTS =
            setOf(
                RecordingEventType.EXERCISE_STARTED,
                RecordingEventType.MOVEMENT_CUE,
                RecordingEventType.REPETITION_STARTED,
                RecordingEventType.REPETITION_COMPLETED,
                RecordingEventType.EXERCISE_PAUSED,
                RecordingEventType.EXERCISE_RESUMED,
                RecordingEventType.EXERCISE_COMPLETED,
                RecordingEventType.SENSOR_DISCONNECTED,
                RecordingEventType.SENSOR_RECONNECTED,
            )
    }
}

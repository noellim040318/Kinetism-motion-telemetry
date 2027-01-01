@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A sink whose `open` or `close` can be held back. */
private class GatedSink(
    val memory: MemorySink = MemorySink(),
) : RecordingSink by memory {
    var openGate: CompletableDeferred<Unit>? = null
    var closeDelayMillis = 0L

    override suspend fun open(record: RecordingRecord) {
        openGate?.await()
        memory.open(record)
    }

    override suspend fun close(summary: RecordingSummary) {
        delay(closeDelayMillis)
        memory.close(summary)
    }
}

private val DEMO = RecordingOwner("demo-patient-account", isDemo = true)
private val REAL = RecordingOwner("real-patient-account", isDemo = false)

/** The recorder is told nothing about a role: every real account is refused alike. */
private val REAL_THERAPIST = RecordingOwner("real-therapist-account", isDemo = false)
private val SIMULATED = EngineeringRecordingRequest(Source.SIMULATOR)
private val HARDWARE = EngineeringRecordingRequest(Source.BLUETOOTH)

private class Rig(
    test: TestScope,
    debuggable: Boolean = true,
    val clock: RecordingClock = TestClock(),
    sinkFactory: ((Int) -> RecordingSink)? = null,
) {
    val sinks = mutableListOf<GatedSink>()

    /** Applied to the next sinks as they are made. */
    var openGate: CompletableDeferred<Unit>? = null
    private val dispatcher = StandardTestDispatcher(test.testScheduler)
    lateinit var token: SourceToken

    val controller =
        RecordingController(
            parentScope = CoroutineScope(dispatcher + SupervisorJob()),
            policy = RecordingPolicy(debuggable),
            appVersion = "1.0.0",
            newSink = {
                sinkFactory?.invoke(sinks.size) ?: GatedSink().also {
                    it.openGate = openGate
                    sinks += it
                }
            },
            clock = clock,
            newRecordingId = idGenerator(),
            laneFactory = { dispatcher },
        )

    val state get() = controller.state.value
    val memory get() = sinks.last().memory

    fun ready(
        source: Source = Source.SIMULATOR,
        owner: RecordingOwner = DEMO,
        scope: EngineeringScope = EngineeringScope.SIMULATOR_ONLY,
    ) = apply {
        controller.updateOwner(owner)
        token = controller.sourceConnected(source)
        controller.setForeground(true)
        controller.enableEngineering(scope)
    }

    suspend fun started(request: EngineeringRecordingRequest = SIMULATED): RecordingHandle = assertIs<RecordingStartResult.Started>(controller.start(request)).handle
}

class RecordingControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private suspend fun Rig.rejection(request: EngineeringRecordingRequest = SIMULATED): RecordingRejection {
        val result = assertIs<RecordingStartResult.Rejected>(controller.start(request))
        assertTrue(sinks.isEmpty(), "a refused start must not open a sink")
        return result.reason
    }

    // ---- Policy

    @Test
    fun recordingIsDisabledByDefault() = runTest {
        val rig = Rig(this)
        assertNull(rig.state.engineeringScope)
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        assertEquals(RecordingRejection.NOT_ENABLED, rig.rejection())
    }

    @Test
    fun releaseBuildCannotBeEnabled() = runTest {
        val rig = Rig(this, debuggable = false).ready()
        assertFalse(rig.controller.enableEngineering(EngineeringScope.NON_PARTICIPANT_HARDWARE))
        assertEquals(RecordingRejection.BUILD_NOT_ELIGIBLE, rig.rejection())
    }

    @Test
    fun enablementIsNeededAndNeedsAnOwner() = runTest {
        val rig = Rig(this)
        assertFalse(rig.controller.enableEngineering(EngineeringScope.SIMULATOR_ONLY))
        rig.controller.updateOwner(DEMO)
        rig.controller.sourceConnected(Source.SIMULATOR)
        rig.controller.setForeground(true)
        assertEquals(RecordingRejection.NOT_ENABLED, rig.rejection())
    }

    @Test
    fun researchAndClinicalCaptureAreRefused() = runTest {
        val rig = Rig(this).ready()
        assertEquals(RecordingRejection.RESEARCH_NOT_AVAILABLE, rig.rejection(SIMULATED.copy(requestedOrigin = DataOrigin.AUTHORIZED_RESEARCH)))
        assertEquals(RecordingRejection.CLINICAL_CAPTURE_NOT_AVAILABLE, rig.rejection(SIMULATED.copy(requestedOrigin = DataOrigin.ROUTINE_CLINICAL_CARE)))
    }

    @Test
    fun wifiAndMissingSourcesAreRefused() = runTest {
        val rig = Rig(this).ready(source = Source.WIFI)
        assertEquals(RecordingRejection.UNSUPPORTED_SOURCE, rig.rejection(EngineeringRecordingRequest(Source.WIFI)))
        rig.controller.invalidateSource()
        assertEquals(RecordingRejection.UNSUPPORTED_SOURCE, rig.rejection(EngineeringRecordingRequest(Source.NONE)))
        assertEquals(RecordingRejection.SOURCE_MISMATCH, rig.rejection())
    }

    @Test
    fun requestedSourceMustBeTheActiveOne() = runTest {
        val rig = Rig(this).ready(source = Source.BLUETOOTH)
        assertEquals(RecordingRejection.SOURCE_MISMATCH, rig.rejection(SIMULATED))
    }

    @Test
    fun backgroundAndSignedOutAreRefused() = runTest {
        val rig = Rig(this).ready()
        rig.controller.setForeground(false)
        assertEquals(RecordingRejection.NOT_FOREGROUND, rig.rejection())
        rig.controller.invalidateOwner()
        // Signing out also withdraws the enablement.
        assertNull(rig.state.engineeringScope)
        assertEquals(RecordingRejection.NOT_ENABLED, rig.rejection())
    }

    @Test
    fun hardwareNeedsItsOwnScope() = runTest {
        val simulatorOnly = Rig(this).ready(source = Source.BLUETOOTH)
        assertEquals(RecordingRejection.HARDWARE_NOT_APPROVED, simulatorOnly.rejection(HARDWARE))

        val approved = Rig(this).ready(source = Source.BLUETOOTH, scope = EngineeringScope.NON_PARTICIPANT_HARDWARE)
        approved.started(HARDWARE)
        val metadata = assertNotNull(approved.memory.opened).metadata
        assertEquals(DataOrigin.ENGINEERING_TEST, metadata.origin)
        assertNull(metadata.participantRef)
        assertFalse(metadata.research.isGranted)
    }

    @Test
    fun realAccountsCannotRecordAnything() = runTest {
        for (owner in listOf(REAL, REAL_THERAPIST)) {
            for (source in listOf(Source.SIMULATOR, Source.BLUETOOTH)) {
                val rig = Rig(this).ready(source = source, owner = owner)
                assertNull(rig.state.engineeringScope)
                assertFalse(rig.controller.enableEngineering(EngineeringScope.SIMULATOR_ONLY))
                assertFalse(rig.controller.enableEngineering(EngineeringScope.NON_PARTICIPANT_HARDWARE))
                assertEquals(RecordingRejection.NOT_ENABLED, rig.rejection(EngineeringRecordingRequest(source)))
            }
        }
        val policy = RecordingPolicy(true)
        for (owner in listOf(REAL, REAL_THERAPIST)) {
            assertEquals(RecordingRejection.DEMO_ACCOUNT_REQUIRED, policy.refusal(SIMULATED, EngineeringScope.SIMULATOR_ONLY, owner, true, Source.SIMULATOR))
        }
    }

    @Test
    fun simulatorNeedsTheSyntheticMode() = runTest {
        val rig = Rig(this).ready(scope = EngineeringScope.NON_PARTICIPANT_HARDWARE)
        assertEquals(RecordingRejection.MODE_MISMATCH, rig.rejection())
    }

    @Test
    fun simulatorRecordingIsSyntheticLocalAndWithoutClinicalData() = runTest {
        val rig = Rig(this).ready()
        rig.started(SIMULATED.copy(requestedOrigin = DataOrigin.ENGINEERING_TEST, movement = Movement.ELBOW_FLEXION))

        val record = assertNotNull(rig.memory.opened)
        val metadata = record.metadata
        assertEquals(DataOrigin.SYNTHETIC, metadata.origin)
        assertEquals(Source.SIMULATOR, metadata.sensorSource)
        assertEquals(RecordingPurpose.ENGINEERING, metadata.purpose)
        assertEquals(RecordingTrigger.MANUAL_RESEARCH, metadata.trigger)
        assertEquals(Movement.ELBOW_FLEXION, metadata.movement)
        assertNull(metadata.participantRef)
        assertNull(metadata.assessmentId)
        assertNull(metadata.exerciseId)
        assertNull(metadata.calibration)
        assertNull(metadata.calibrationRef)
        assertNull(metadata.assistance)
        assertNull(metadata.gravity)
        assertNull(metadata.firmwareVersion)
        assertFalse(metadata.research.isGranted)
        assertEquals(TransferDestination.LOCAL_ONLY, record.transfer.destination)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, record.transfer.eligibility)
    }

    @Test
    fun stateAndOwnerTextHideTheAccount() = runTest {
        val rig = Rig(this).ready()
        rig.controller.stop(rig.started())
        assertFalse(DEMO.accountRef in rig.state.toString())
        assertFalse(DEMO.accountRef in DEMO.toString())
    }

    // ---- Handles

    @Test
    fun secondStartIsRefused() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        assertEquals(RecordingRejection.BUSY, assertIs<RecordingStartResult.Rejected>(rig.controller.start(SIMULATED)).reason)
        assertEquals(1, rig.sinks.size)
        assertEquals(ControllerPhase.ACTIVE, rig.state.phase)
        assertEquals(handle.recordingId, rig.state.recordingId)
    }

    @Test
    fun handleRecordsBytesAndEventsAndStops() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        val bytes = PAIR.copyOf()
        assertEquals(SubmitResult.ACCEPTED, rig.controller.onRaw(rig.token, bytes))
        bytes.fill(0)
        assertTrue(rig.controller.recordEvent(handle, RecordingEventType.REPETITION_COMPLETED, 0))
        assertFalse(rig.controller.recordEvent(handle, RecordingEventType.REPETITION_COMPLETED))
        assertFalse(rig.controller.recordEvent(handle, RecordingEventType.RECORDING_STOPPED))

        val outcome = assertNotNull(rig.controller.stop(handle))
        assertTrue(outcome.succeeded)
        assertEquals(RecordingState.COMPLETED, outcome.state)
        assertEquals(QualityStatus.NOT_ASSESSED, outcome.quality?.qualityStatus)
        assertEquals(outcome, rig.state.lastOutcome)
        assertTrue(rig.memory.packets.single().payload.contentEquals(PAIR))
        assertTrue(rig.memory.events.any { it.type == RecordingEventType.REPETITION_COMPLETED })
    }

    @Test
    fun staleHandleTouchesNothingNewer() = runTest {
        val rig = Rig(this).ready()
        val old = rig.started()
        rig.controller.stop(old)
        val new = rig.started()

        assertNull(rig.controller.stop(old))
        assertFalse(rig.controller.interrupt(old))
        assertFalse(rig.controller.recordEvent(old, RecordingEventType.EXERCISE_STARTED))
        advanceUntilIdle()
        assertEquals(ControllerPhase.ACTIVE, rig.state.phase)
        assertEquals(new.recordingId, rig.state.recordingId)
        assertNotEquals(old.recordingId, new.recordingId)
        assertTrue(rig.memory.closedWith.isEmpty())
        assertFalse(rig.memory.events.any { it.type == RecordingEventType.EXERCISE_STARTED })
    }

    @Test
    fun concurrentStopsShareOneOutcome() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        val first = async { rig.controller.stop(handle) }
        val second = async { rig.controller.stop(handle) }
        advanceUntilIdle()
        assertNotNull(first.await())
        assertEquals(first.await(), second.await())
        assertEquals(1, rig.memory.closedWith.size)
    }

    // ---- The start window

    /** Starts with `open` held back, runs [whileOpening], then lets the sink open. */
    private fun startInterruptedBy(
        expected: EventReason,
        whileOpening: (Rig) -> Unit,
    ) = runTest {
        val rig = Rig(this).ready()
        val gate = CompletableDeferred<Unit>()
        rig.openGate = gate
        val start = async { rig.controller.start(SIMULATED) }
        runCurrent()
        assertEquals(ControllerPhase.STARTING, rig.state.phase)

        whileOpening(rig)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(rig.token, PAIR))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(RecordingRejection.START_INVALIDATED, assertIs<RecordingStartResult.Rejected>(start.await()).reason)
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        assertEquals(RecordingState.INTERRUPTED, rig.state.lastOutcome?.state)
        assertEquals(expected, rig.state.lastOutcome?.reason)
        assertEquals(1, rig.memory.closedWith.size)
        assertTrue(rig.memory.packets.isEmpty())
    }

    @Test
    fun logoutWhileOpening() = startInterruptedBy(EventReason.ACCOUNT_CHANGED) { it.controller.invalidateOwner() }

    @Test
    fun logoutAndLoginOfTheSameOwnerWhileOpening() = startInterruptedBy(EventReason.ACCOUNT_CHANGED) {
        it.controller.invalidateOwner()
        it.controller.updateOwner(DEMO)
        it.controller.enableEngineering(EngineeringScope.SIMULATOR_ONLY)
    }

    @Test
    fun sourceChangeWhileOpening() = startInterruptedBy(EventReason.SENSOR_LOST) { it.controller.sourceConnected(Source.BLUETOOTH) }

    @Test
    fun sourceAwayAndBackWhileOpening() = startInterruptedBy(EventReason.SENSOR_LOST) {
        it.controller.sourceConnected(Source.BLUETOOTH)
        it.controller.sourceConnected(Source.SIMULATOR)
    }

    @Test
    fun backgroundAndReturnWhileOpening() = startInterruptedBy(EventReason.APP_BACKGROUNDED) {
        it.controller.setForeground(false)
        it.controller.setForeground(true)
    }

    @Test
    fun disableAndEnableWhileOpening() = startInterruptedBy(EventReason.USER_REQUEST) {
        it.controller.disableEngineering()
        it.controller.enableEngineering(EngineeringScope.SIMULATOR_ONLY)
    }

    @Test
    fun cancelPendingStartWhileOpening() = startInterruptedBy(EventReason.USER_REQUEST) { it.controller.cancelPendingStart() }

    @Test
    fun cancelledCallerLeavesNoRecordingBehind() = runTest {
        val rig = Rig(this).ready()
        val gate = CompletableDeferred<Unit>()
        rig.openGate = gate
        val start = async { rig.controller.start(SIMULATED) }
        runCurrent()
        start.cancel()
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        assertEquals(RecordingState.INTERRUPTED, rig.state.lastOutcome?.state)
        assertEquals(1, rig.memory.closedWith.size)
        rig.openGate = null
        rig.started()
    }

    // ---- While recording

    @Test
    fun ownerChangeInterruptsAndKeepsAcceptedData() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        rig.controller.onRaw(rig.token, PAIR)
        rig.controller.updateOwner(REAL)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(rig.token, PAIR))
        assertFalse(rig.controller.recordEvent(handle, RecordingEventType.EXERCISE_STARTED))
        advanceUntilIdle()

        val outcome = assertNotNull(rig.state.lastOutcome)
        assertEquals(RecordingState.INTERRUPTED, outcome.state)
        assertEquals(EventReason.ACCOUNT_CHANGED, outcome.reason)
        assertEquals(QualityStatus.REJECTED, outcome.quality?.qualityStatus)
        assertFalse(outcome.succeeded)
        assertEquals(1, rig.memory.packets.size)
    }

    @Test
    fun sameOwnerReportedAgainChangesNothing() = runTest {
        val rig = Rig(this).ready()
        rig.started()
        rig.controller.updateOwner(DEMO.copy())
        assertEquals(ControllerPhase.ACTIVE, rig.state.phase)
    }

    @Test
    fun sourceChangeInterruptsAndOldTokenStaysDead() = runTest {
        val rig = Rig(this).ready()
        rig.started()
        val old = rig.token
        val new = rig.controller.sourceConnected(Source.SIMULATOR)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(old, PAIR))
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(new, PAIR))
        advanceUntilIdle()
        assertEquals(EventReason.SENSOR_LOST, rig.state.lastOutcome?.reason)
        assertTrue(rig.memory.events.any { it.type == RecordingEventType.SOURCE_CHANGED })

        rig.started()
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(old, PAIR))
        assertEquals(SubmitResult.ACCEPTED, rig.controller.onRaw(new, PAIR))
        advanceUntilIdle()
        assertEquals(1, rig.memory.packets.size)
    }

    @Test
    fun finalizingSessionBlocksTheNextOneButNotTheCaller() = runTest {
        val rig = Rig(this).ready()
        rig.started()
        rig.sinks.last().closeDelayMillis = 20_000
        rig.controller.setForeground(false)
        rig.controller.setForeground(true)
        assertEquals(ControllerPhase.FINALIZING, rig.state.phase)
        assertEquals(RecordingRejection.BUSY, assertIs<RecordingStartResult.Rejected>(rig.controller.start(SIMULATED)).reason)
        advanceUntilIdle()
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        rig.started()
    }

    @Test
    fun eachSessionKeepsItsOwnData() = runTest {
        val rig = Rig(this).ready()
        val first = rig.started()
        rig.controller.onRaw(rig.token, PAIR)
        rig.controller.stop(first)
        val second = rig.started()
        rig.controller.onRaw(rig.token, UPPER_ONLY)
        rig.controller.stop(second)

        val (a, b) = rig.sinks.map { it.memory.packets.single() }
        assertEquals(first.recordingId, a.recordingId)
        assertEquals(second.recordingId, b.recordingId)
        assertTrue(b.payload.contentEquals(UPPER_ONLY))
        assertEquals(0L, b.packetId)
    }

    // ---- Failures

    @Test
    fun sinkOpenFailureIsReportedAndRecoverable() = runTest {
        var fail = true
        val rig = Rig(this, sinkFactory = { MemorySink().also { sink -> sink.failOpen = fail } }).ready()
        assertEquals(RecordingRejection.SINK_OPEN_FAILED, assertIs<RecordingStartResult.Rejected>(rig.controller.start(SIMULATED)).reason)
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        fail = false
        rig.started()
    }

    @Test
    fun throwingSinkFactoryDoesNotEscape() = runTest {
        val rig = Rig(this, sinkFactory = { error("no storage") }).ready()
        assertEquals(RecordingRejection.SINK_OPEN_FAILED, assertIs<RecordingStartResult.Rejected>(rig.controller.start(SIMULATED)).reason)
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
    }

    @Test
    fun engineFailureReachesTheStateWithoutACall() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        rig.memory.failPacketsFrom = 0
        rig.controller.onRaw(rig.token, PAIR)
        advanceUntilIdle()

        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        val outcome = assertNotNull(rig.state.lastOutcome)
        assertEquals(RecordingState.FAILED, outcome.state)
        assertEquals(EventReason.OUTPUT_ERROR, outcome.reason)
        assertFalse(outcome.succeeded)
        assertNull(rig.controller.stop(handle))
        rig.started()
    }

    @Test
    fun bufferOverflowRejectsQuality() = runTest {
        val rig = Rig(this).ready()
        val handle = rig.started()
        // The consumer does not run until the test dispatcher does: it holds one, then the queue fills.
        val results = List(RecordingController.ENGINE_CONFIG.bufferCapacity + 2) { rig.controller.onRaw(rig.token, PAIR) }
        assertEquals(SubmitResult.DROPPED_BUFFER_FULL, results.last())
        val outcome = assertNotNull(rig.controller.stop(handle))
        assertEquals(QualityStatus.REJECTED, outcome.quality?.qualityStatus)
        assertEquals(1L, outcome.quality?.bufferDrops)
    }

    @Test
    fun closeIsGivenThirtySeconds() = runTest {
        assertEquals(30_000L, RecordingController.ENGINE_CONFIG.closeTimeoutMillis)
        val rig = Rig(this).ready()
        val slow = rig.started()
        rig.sinks.last().closeDelayMillis = 29_000
        assertEquals(RecordingState.COMPLETED, rig.controller.stop(slow)?.state)

        val stuck = rig.started()
        rig.sinks.last().closeDelayMillis = 31_000
        val outcome = assertNotNull(rig.controller.stop(stuck))
        assertEquals(RecordingState.FAILED, outcome.state)
        assertFalse(outcome.succeeded)
    }

    @Test
    fun timesComeFromTheInjectedClock() = runTest {
        val clock = TestClock(nanos = 77_000_000L)
        val rig = Rig(this, clock = clock).ready()
        val handle = rig.started()
        clock.advanceMillis(40)
        rig.controller.onRaw(rig.token, PAIR)
        clock.advanceMillis(60)
        val outcome = assertNotNull(rig.controller.stop(handle))

        assertEquals(77_000_000L, rig.memory.opened?.metadata?.monotonicStartNanos)
        assertEquals(117_000_000L, rig.memory.packets.single().receivedAtNanos)
        assertEquals(100_000_000L, outcome.quality?.durationNanos)
    }

    @Test
    fun twoProducersAreCounted() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var block = false
        val clock =
            object : RecordingClock {
                override fun monotonicNanos(): Long {
                    if (block) {
                        block = false
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                    return 1
                }

                override fun utcMillis() = 1L
            }
        val rig = Rig(this, clock = clock).ready()
        val handle = rig.started()

        block = true
        val first = thread { rig.controller.onRaw(rig.token, PAIR) }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val second = thread { rig.controller.onRaw(rig.token, PAIR) }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (rig.controller.producerViolations == 0 && System.nanoTime() < deadline) Thread.yield()
        release.countDown()
        first.join()
        second.join()

        assertEquals(1, rig.controller.stop(handle)?.producerViolations)
    }

    /**
     * A clock that can be told to fail. A failing wall clock makes the engine's finalization
     * itself throw; one failing monotonic read crashes the consumer, so it ends on its own.
     */
    private class FailingUtcClock : RecordingClock {
        var fail = false
        var failMonotonicOnce = false

        override fun monotonicNanos(): Long {
            if (failMonotonicOnce) {
                failMonotonicOnce = false
                error("clock failed")
            }
            return 1L
        }

        override fun utcMillis() = if (fail) error("clock failed") else 1L
    }

    @Test
    fun finalizationThatThrowsAfterAnEngineFailureDoesNotStayActive() = runTest {
        val clock = FailingUtcClock()
        val rig = Rig(this, clock = clock).ready()
        rig.started()
        val failed = rig.memory
        rig.controller.onRaw(rig.token, PAIR)
        clock.fail = true
        clock.failMonotonicOnce = true
        advanceUntilIdle()

        assertEquals(ControllerPhase.IDLE, rig.state.phase)
        assertEquals(RecordingState.FAILED, rig.state.lastOutcome?.state)
        assertEquals(EventReason.INTERNAL_ERROR, rig.state.lastOutcome?.reason)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, rig.controller.onRaw(rig.token, PAIR))

        clock.fail = false
        val next = rig.started()
        rig.controller.onRaw(rig.token, PAIR)
        assertTrue(assertNotNull(rig.controller.stop(next)).succeeded)
        assertTrue(failed.closedWith.isEmpty())
        assertEquals(1, rig.memory.packets.size)
    }

    @Test
    fun finalizationThatThrowsOnStopReportsFailure() = runTest {
        val clock = FailingUtcClock()
        val rig = Rig(this, clock = clock).ready()
        val handle = rig.started()
        clock.fail = true
        val outcome = assertNotNull(rig.controller.stop(handle))
        assertFalse(outcome.succeeded)
        assertEquals(RecordingState.FAILED, outcome.state)
        assertEquals(ControllerPhase.IDLE, rig.state.phase)
    }

    @Test
    fun disposeClosesTheRecordingAndRefusesMore() = runTest {
        val rig = Rig(this).ready()
        rig.started()
        rig.controller.dispose()
        assertEquals(1, rig.memory.closedWith.size)
        assertEquals(RecordingState.INTERRUPTED, rig.state.lastOutcome?.state)
        assertEquals(RecordingRejection.DISPOSED, assertIs<RecordingStartResult.Rejected>(rig.controller.start(SIMULATED)).reason)
    }

    @Test
    fun fileSinkProducesAVerifiedRecording() = runTest {
        val root = folder.newFolder()
        val sinks = mutableListOf<FileRecordingSink>()
        val rig = Rig(this, sinkFactory = { FileRecordingSink(root).also { sinks += it } }).ready()
        val handle = rig.started()
        repeat(50) { rig.controller.onRaw(rig.token, elbowFlexionPayload(it)) }
        assertTrue(assertNotNull(rig.controller.stop(handle)).succeeded)

        val report = RecordingVerifier.verify(assertNotNull(sinks.single().directory))
        assertTrue(report.isValid, report.problems.toString())
    }
}

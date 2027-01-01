@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Finalization, bounded failure handling and authorization races of the recording engine. */
class RecordingEngineReliabilityTest {
    private val clock = TestClock()

    private fun TestScope.engine(
        config: RecordingEngineConfig = RecordingEngineConfig(),
        decoderFor: (UUID) -> RecordingPacketDecoder = { RecordingPacketDecoder(it) },
        lanes: () -> CoroutineDispatcher = { StandardTestDispatcher(testScheduler) },
    ) = RecordingEngine(backgroundScope, clock, config, idGenerator(), decoderFor, lanes)

    private suspend fun RecordingEngine.begin(
        sink: MemorySink,
        metadata: RecordingMetadata = syntheticMetadata(),
        auth: CurrentResearchAuthorization? = null,
    ) = start(metadata, OWNER, sink, auth).let { assertIs<StartResult.Started>(it, it.toString()) }

    private suspend fun awaitNoAbandonedOutputs(e: RecordingEngine) = withContext(Dispatchers.Default) {
        withTimeout(5_000) { while (e.abandonedOutputs > 0) delay(10) }
    }

    // ---- automatic finalization: no stop() needed ----

    @Test
    fun outputFailureFinalizesTheSinkWithoutAnyCall() = runTest {
        val e = engine()
        val sink = MemorySink()
        sink.failPacketsFrom = 1
        e.begin(sink)
        repeat(4) { e.submit(PAIR) }
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.FAILED, s.state)
        assertEquals(1, sink.closedWith.size)
        assertEquals(1, sink.packets.size)
        assertFalse(e.isRecording)
        assertNull(e.stop())
        e.begin(MemorySink())
    }

    @Test
    fun withdrawalFinalizesTheSinkWithoutAnyCall() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(2) { e.submit(PAIR) }
        e.updateAuthorization(currentAuth(status = AuthorizationStatus.WITHDRAWN))
        runCurrent()
        assertEquals(RecordingState.INTERRUPTED, e.lastSummary.value?.state)
        assertEquals(1, sink.closedWith.size)
        assertEquals(RecordingEventType.RECORDING_INTERRUPTED, sink.events.last().type)
        assertNull(e.stop())
        e.begin(MemorySink()) // the engine is free again
    }

    @Test
    fun expiryFinalizesTheSinkWithoutAnyCall() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth(expires = clock.utc + 100))
        clock.advanceMillis(101)
        e.revalidateAuthorization()
        runCurrent()
        assertEquals(EventReason.AUTHORIZATION_EXPIRED, e.lastSummary.value?.record?.lifecycle?.interruption?.reason)
        assertEquals(1, sink.closedWith.size)
    }

    @Test
    fun ownerChangeFinalizesTheSinkWithoutAnyCall() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        e.submit(PAIR)
        e.ownerChanged("another-account")
        runCurrent()
        assertEquals(EventReason.ACCOUNT_CHANGED, e.lastSummary.value?.record?.lifecycle?.interruption?.reason)
        assertEquals(1, sink.closedWith.size)
        assertEquals(1, sink.packets.size)
    }

    @Test
    fun parentScopeCancellationAfterSomeWorkKeepsTheDataAndClosesTheSink() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val e = RecordingEngine(scope, clock, RecordingEngineConfig(), idGenerator(), laneFactory = { StandardTestDispatcher(testScheduler) })
        val sink = MemorySink()
        e.begin(sink)
        repeat(2) { e.submit(PAIR) }
        runCurrent()
        scope.cancel()
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(EventReason.SCOPE_CANCELLED, s.record.lifecycle.interruption?.reason)
        assertEquals(2, sink.packets.size)
        assertEquals(0, s.stats.unprocessed)
        assertEquals(1, sink.closedWith.size)
        assertEquals(0, e.abandonedOutputs)
    }

    @Test
    fun concurrentStopInterruptAndReleaseCloseTheSinkOnce() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(3) { e.submit(PAIR) }
        val a = async { e.stop() }
        val b = async { e.interrupt(EventReason.USER_REQUEST) }
        val c = async { e.release() }
        val first = assertNotNull(a.await())
        assertSame(first, b.await())
        c.await()
        assertEquals(1, sink.closedWith.size)
        assertEquals(3, sink.packets.size)
        assertEquals(first, e.lastSummary.value)
    }

    @Test
    fun aFinishedRecordingIsNotChangedByLaterCleanupCalls() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth())
        e.submit(PAIR)
        val done = assertNotNull(e.stop())
        assertEquals(RecordingState.COMPLETED, done.state)
        e.ownerChanged("someone-else")
        e.updateAuthorization(null)
        e.revalidateAuthorization()
        assertNull(e.interrupt())
        e.release()
        runCurrent()
        assertSame(done, e.lastSummary.value)
        assertEquals(1, sink.closedWith.size)
        assertEquals(RecordingState.COMPLETED, e.lastSummary.value?.state)
        assertEquals(2, sink.events.size) // started, stopped: nothing added
    }

    // ---- sink failure and bounded waiting ----

    @Test
    fun aSinkThatFailsToCloseIsNotRetriedAndTheEngineRecovers() = runTest {
        val e = engine()
        val sink = MemorySink()
        sink.failClose = true
        e.begin(sink)
        e.submit(PAIR)
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.FAILED, s.state)
        assertEquals(1, sink.closedWith.size)
        assertEquals(1, s.stats.outputErrors)
        e.begin(MemorySink())
    }

    @Test
    fun aNonRespondingWriteMakesStopFailWithinTheDocumentedBound() = runTest {
        val config = RecordingEngineConfig(drainTimeoutMillis = 1_000, sinkTimeoutMillis = 500)
        val e = engine(config)
        val sink = MemorySink()
        sink.hang = true
        e.begin(sink)
        repeat(3) { e.submit(PAIR) }
        val before = testScheduler.currentTime
        val s = assertNotNull(e.stop())
        val elapsed = testScheduler.currentTime - before
        assertEquals(RecordingState.FAILED, s.state)
        assertTrue(elapsed in 1..config.maxFinalizationMillis, "elapsed=$elapsed")
        assertEquals(0, e.abandonedOutputs)
    }

    @Test
    fun aSinkThatNeverClosesIsReportedFailedNotCompleted() = runTest {
        val config = RecordingEngineConfig(sinkTimeoutMillis = 300)
        val e = engine(config)
        val sink = MemorySink()
        sink.hangClose = true
        e.begin(sink)
        repeat(2) { e.submit(PAIR) }
        val before = testScheduler.currentTime
        val s = assertNotNull(e.stop())
        assertTrue(testScheduler.currentTime - before <= config.maxFinalizationMillis)
        assertEquals(RecordingState.FAILED, s.state)
        assertEquals(CompletionStatus.FAILED, s.quality.completion)
        assertEquals(2, sink.packets.size)
        assertTrue(sink.closedWith.isEmpty())
        assertEquals(s, e.lastSummary.value)
    }

    @Test
    fun aClosingEventThatNeverFinishesFailsTheRecordingAndSkipsClose() = runTest {
        val e = engine(RecordingEngineConfig(sinkTimeoutMillis = 300))
        val sink = MemorySink()
        sink.hangClosingEvent = true
        e.begin(sink)
        e.submit(PAIR)
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.FAILED, s.state)
        assertTrue(sink.closedWith.isEmpty(), "an unresponsive sink is not called again")
        assertTrue(s.stats.outputErrors >= 1)
    }

    /**
     * Real threads and real time: a blocking call cannot be simulated in virtual time. The test
     * waits until the write is inside the blocking call, and always frees the thread at the end.
     */
    @Test
    fun anUnstoppableBlockedWriteIsAbandonedAndTheNextRecordingIsIsolated() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val latch = CountDownLatch(1)
        val config = RecordingEngineConfig(drainTimeoutMillis = 200, sinkTimeoutMillis = 200, maxAbandonedOutputs = 2)
        val e = RecordingEngine(scope, RecordingClock.SYSTEM, config, idGenerator())
        val stuck = MemorySink()
        stuck.blockingLatch = latch
        try {
            e.begin(stuck)
            repeat(3) { e.submit(PAIR) }
            assertTrue(withContext(Dispatchers.Default) { stuck.entered.await(5, TimeUnit.SECONDS) }, "the write must be inside the blocking call")
            val started = System.nanoTime()
            val failed = assertNotNull(e.stop())
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < config.maxFinalizationMillis + 2_000, "stop took $elapsedMillis ms")
            assertEquals(RecordingState.FAILED, failed.state)
            assertTrue(stuck.closedWith.isEmpty(), "the stuck sink is never called again")
            assertEquals(1, e.abandonedOutputs)
            assertEquals(1, failed.stats.outputErrors)

            val fresh = MemorySink()
            val freshId = e.begin(fresh).recordingId
            e.submit(UPPER_ONLY)
            val ok = assertNotNull(e.stop())
            assertEquals(RecordingState.COMPLETED, ok.state)
            assertEquals(listOf(0L), fresh.packets.map { it.packetId })
            assertContentEquals(UPPER_ONLY, fresh.packets.single().payload)

            // The old thread finally returns. Only the old sink and old session see it.
            latch.countDown()
            awaitNoAbandonedOutputs(e)
            assertEquals(freshId, e.lastSummary.value?.recordingId)
            assertEquals(ok, e.lastSummary.value)
            assertEquals(1, fresh.packets.size)
            assertTrue(fresh.packets.all { it.recordingId == freshId })
            assertEquals(0, failed.stats.packetsWritten, "a published summary is immutable")
        } finally {
            latch.countDown()
            awaitNoAbandonedOutputs(e)
            scope.cancel()
        }
    }

    @Test
    fun newRecordingsAreRefusedWhileTooManyOutputsAreAbandoned() = runBlocking<Unit> {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val latch = CountDownLatch(1)
        val e = RecordingEngine(scope, RecordingClock.SYSTEM, RecordingEngineConfig(drainTimeoutMillis = 200, sinkTimeoutMillis = 200, maxAbandonedOutputs = 1), idGenerator())
        val stuck = MemorySink()
        stuck.blockingLatch = latch
        try {
            e.begin(stuck)
            e.submit(PAIR)
            assertTrue(withContext(Dispatchers.Default) { stuck.entered.await(5, TimeUnit.SECONDS) })
            assertEquals(RecordingState.FAILED, e.stop()?.state)
            assertEquals(StartResult.Rejected(StartRejection.OUTPUT_UNAVAILABLE), e.start(syntheticMetadata(), OWNER, MemorySink()))
            latch.countDown()
            awaitNoAbandonedOutputs(e)
            e.begin(MemorySink())
            assertNotNull(e.stop())
        } finally {
            latch.countDown()
            awaitNoAbandonedOutputs(e)
            scope.cancel()
        }
    }

    @Test
    fun aFailedSessionNeverLeaksIntoTheNextOne() = runTest {
        val e = engine(RecordingEngineConfig(drainTimeoutMillis = 100, sinkTimeoutMillis = 100))
        val bad = MemorySink()
        bad.hang = true
        e.begin(bad)
        repeat(4) { e.submit(PAIR) }
        assertEquals(RecordingState.FAILED, e.stop()?.state)
        val good = MemorySink()
        val id = e.begin(good).recordingId
        e.submit(FOREARM_ONLY)
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.COMPLETED, s.state)
        assertEquals(1, s.stats.received)
        assertEquals(0, s.stats.unprocessed)
        assertTrue(good.packets.all { it.recordingId == id })
        assertTrue(good.events.all { it.recordingId == id })
    }

    // ---- authorization races ----

    @Test
    fun withdrawalWhileStoppingDiscardsTheRestOfTheQueue() = runTest {
        val e = engine()
        val sink = MemorySink()
        val gate = CompletableDeferred<Unit>()
        sink.gate = gate
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(5) { e.submit(PAIR) }
        runCurrent() // the consumer is inside the write of packet 0
        val stopping = async { e.stop() }
        runCurrent()
        e.updateAuthorization(null)
        gate.complete(Unit)
        val s = assertNotNull(stopping.await())
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(EventReason.AUTHORIZATION_WITHDRAWN, s.record.lifecycle.interruption?.reason)
        assertEquals(1, sink.packets.size)
        assertEquals(4, s.stats.discarded)
        assertEquals(4, s.stats.unprocessed)
        assertEquals(5, s.stats.received)
        assertEquals(1, sink.closedWith.size)
    }

    @Test
    fun aWriteAlreadyInProgressWhenAuthorizationIsLostCompletesButNothingNewStarts() = runTest {
        val e = engine()
        val sink = MemorySink()
        val gate = CompletableDeferred<Unit>()
        sink.gate = gate
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(4) { e.submit(PAIR) }
        runCurrent()
        e.updateAuthorization(currentAuth(status = AuthorizationStatus.WITHDRAWN))
        gate.complete(Unit)
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(1, sink.packets.size, "the write that had started finished; it is not undone")
        assertEquals(0, sink.samples.size, "no new write starts after the loss, so the packet has no sample")
        assertEquals(1, s.stats.packetsWritten)
        assertEquals(0, s.stats.samplesWritten)
        assertEquals(3, s.stats.discarded)
        assertEquals(3, s.stats.unprocessed)
        assertEquals(s.stats.received, s.stats.resolved + s.stats.unprocessed + s.stats.bufferDrops)
    }

    @Test
    fun aPacketBeingDecodedWhenAuthorizationIsLostIsNeitherCountedNorWritten() = runTest {
        lateinit var e: RecordingEngine
        val decoder = { id: UUID -> RecordingPacketDecoder(id) { bytes -> com.kinetism.domain.sensor.FrameParser.parse(bytes).also { e.updateAuthorization(null) } } }
        e = engine(decoderFor = decoder)
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(2) { e.submit(PAIR) }
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(0, sink.packets.size)
        assertEquals(0, s.stats.decoded)
        assertEquals(2, s.stats.unprocessed)
        assertEquals(2, s.stats.discarded)
        assertEquals(1, sink.closedWith.size)
    }

    @Test
    fun storedAuthorizationIsClearedWhenARecordingEnds() = runTest {
        val e = engine()
        e.begin(MemorySink(), researchMetadata(), currentAuth())
        e.stop()
        assertEquals(
            StartResult.Rejected(StartRejection.NOT_AUTHORIZED, DenyReason.NO_CURRENT_AUTHORIZATION),
            e.start(researchMetadata(), OWNER, MemorySink()),
        )
    }

    // ---- ordering contract ----

    @Test
    fun aSingleProducerGetsConsecutiveIdsNondecreasingTimesAndNoOverlapWarning() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(100) {
            clock.advanceMillis(1)
            e.submit(PAIR)
        }
        val s = assertNotNull(e.stop())
        assertEquals(0, s.stats.concurrentSubmissions)
        assertEquals((0L until 100L).toList(), sink.packets.map { it.packetId })
        assertTrue(sink.packets.map { it.receivedAtNanos }.zipWithNext().all { (a, b) -> a < b })
    }
}

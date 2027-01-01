@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingEngineTest {
    private val clock = TestClock()

    private fun TestScope.engine(
        config: RecordingEngineConfig = RecordingEngineConfig(),
        decoderFor: (java.util.UUID) -> RecordingPacketDecoder = { RecordingPacketDecoder(it) },
    ) = RecordingEngine(backgroundScope, clock, config, idGenerator(), decoderFor, laneFactory = { StandardTestDispatcher(testScheduler) })

    private suspend fun RecordingEngine.begin(
        sink: MemorySink,
        metadata: RecordingMetadata = syntheticMetadata(),
        auth: CurrentResearchAuthorization? = null,
    ) = assertIs<StartResult.Started>(start(metadata, OWNER, sink, auth))

    @Test
    fun recordingDisabledRejectsEverythingAndCountsNothing() = runTest {
        val e = engine()
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR))
        assertFalse(e.recordEvent(RecordingEventType.EXERCISE_STARTED))
        assertFalse(e.isRecording)
        assertNull(e.stop())
        assertNull(e.interrupt())
        assertEquals(0, e.snapshot().received)
        assertNull(e.lastSummary.value)
    }

    @Test
    fun startOpensTheSinkWithAFreshIdAndLocalOnlyTransfer() = runTest {
        val e = engine()
        val sink = MemorySink()
        val started = e.begin(sink)
        val opened = assertNotNull(sink.opened)
        assertEquals(started.recordingId, opened.metadata.recordingId)
        assertNotEquals(REC_ID, opened.metadata.recordingId)
        assertEquals(clock.utc, opened.metadata.utcStartMillis)
        assertEquals(clock.nanos, opened.metadata.monotonicStartNanos)
        assertEquals(RecordingState.RECORDING, opened.lifecycle.state)
        assertEquals(RecordingTransfer.LOCAL, opened.transfer)
        assertEquals(RecordingEventType.RECORDING_STARTED, sink.events.single().type)
        assertTrue(e.isRecording)
        assertEquals(RecordingState.RECORDING, e.stats.value.lifecycle.state)
    }

    @Test
    fun normalStopDrainsFinalizesAndClosesTheSinkOnce() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(3) { assertEquals(SubmitResult.ACCEPTED, e.submit(PAIR)) }
        val summary = assertNotNull(e.stop())
        assertEquals(RecordingState.COMPLETED, summary.state)
        assertEquals(3, sink.packets.size)
        assertEquals(3, sink.samples.size)
        assertEquals(listOf(RecordingEventType.RECORDING_STARTED, RecordingEventType.RECORDING_STOPPED), sink.events.map { it.type })
        assertEquals(1, sink.closedWith.size)
        assertEquals(summary, sink.closedWith.single())
        assertEquals(summary, e.lastSummary.value)
        assertTrue(summary.stats.fullyAccounted)
        assertEquals(CompletionStatus.COMPLETE, summary.quality.completion)
        assertEquals(TransferStatus.LOCAL_ONLY, summary.record.transfer.status)
        assertFalse(e.isRecording)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR))
    }

    @Test
    fun overlappingRecordingsAreRejected() = runTest {
        val e = engine()
        val first = MemorySink()
        val id = e.begin(first).recordingId
        val second = MemorySink()
        assertEquals(StartResult.Rejected(StartRejection.ALREADY_RECORDING), e.start(syntheticMetadata(), OWNER, second))
        assertNull(second.opened)
        e.submit(PAIR)
        assertEquals(id, e.stop()?.recordingId)
        assertEquals(1, first.packets.size)
    }

    @Test
    fun repeatedStopIsHarmless() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        val first = e.stop()
        assertNull(e.stop())
        assertNull(e.interrupt())
        assertEquals(1, sink.closedWith.size)
        assertEquals(first, e.lastSummary.value)
    }

    @Test
    fun concurrentStopsShareOneSummary() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        e.submit(PAIR)
        val a = async { e.stop() }
        val b = async { e.stop() }
        assertEquals(a.await(), b.await())
        assertEquals(1, sink.closedWith.size)
    }

    @Test
    fun twoConsecutiveSessionsAreIndependent() = runTest {
        val e = engine()
        val sinkA = MemorySink()
        val idA = e.begin(sinkA).recordingId
        repeat(3) { e.submit(PAIR) }
        val a = assertNotNull(e.stop())
        val sinkB = MemorySink()
        val idB = e.begin(sinkB).recordingId
        e.submit(UPPER_ONLY)
        val b = assertNotNull(e.stop())
        assertNotEquals(idA, idB)
        assertEquals(3, a.stats.received)
        assertEquals(1, b.stats.received)
        assertEquals(listOf(0L), sinkB.packets.map { it.packetId })
        assertTrue(sinkB.packets.all { it.recordingId == idB })
        assertTrue(sinkA.packets.all { it.recordingId == idA })
        assertEquals(a, sinkA.closedWith.single())
    }

    @Test
    fun pairedPacketsKeepWireAndNormalizedValues() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        e.submit("0,0,0,2,0,3,0,4".toByteArray())
        val s = assertNotNull(e.stop())
        val sample = sink.samples.single()
        assertEquals(2.0, sample.wire.upper?.w)
        assertEquals(1.0, sample.normalized.upper?.w)
        assertEquals(0.8, sample.normalized.forearm?.w ?: 0.0, 1e-12)
        assertEquals(1, s.stats.bothSensorFrames)
        assertEquals(sample.packetId, sink.packets.single().packetId)
    }

    @Test
    fun missingSensorIsCountedAndNeverFabricated() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        e.submit(UPPER_ONLY)
        e.submit(FOREARM_ONLY)
        e.submit(PAIR)
        val s = assertNotNull(e.stop())
        assertEquals(2, s.stats.upperReadings)
        assertEquals(2, s.stats.forearmReadings)
        assertEquals(1, s.stats.bothSensorFrames)
        assertNull(sink.samples[0].normalized.forearm)
        assertNull(sink.samples[1].normalized.upper)
        assertTrue(sink.samples.all { it.sensorSequence.isEmpty && it.acquisition.isEmpty && it.synchronization == SensorSynchronization.UNKNOWN })
        assertEquals(3, s.quality.decodedFrames)
    }

    @Test
    fun malformedPayloadsAreWrittenUnchangedWithoutASample() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        val binary = byteArrayOf(0xFF.toByte(), 0x00, 0x2C)
        e.submit(MALFORMED)
        e.submit(binary)
        val s = assertNotNull(e.stop())
        assertEquals(2, s.stats.malformed)
        assertEquals(0, sink.samples.size)
        assertContentEquals(MALFORMED, sink.packets[0].payload)
        assertContentEquals(binary, sink.packets[1].payload)
        assertEquals(ParseStatus.INVALID, sink.packets[0].parse.status)
        assertEquals(2, s.quality.invalidPackets)
        assertTrue(s.stats.fullyAccounted)
    }

    @Test
    fun inconsistentDecoderOutcomesAreCountedAndPreserved() = runTest {
        val disagreeing = { id: java.util.UUID ->
            RecordingPacketDecoder(id) { FrameResult.Ok(com.kinetism.domain.sensor.SensorFrame(com.kinetism.domain.math.Quat(1.0, 0.0, 0.0, 0.0), null)) }
        }
        val e = engine(decoderFor = disagreeing)
        val sink = MemorySink()
        e.begin(sink)
        e.submit(PAIR)
        val s = assertNotNull(e.stop())
        assertEquals(1, s.stats.inconsistent)
        assertEquals(0, s.stats.decoded)
        assertEquals(0, sink.samples.size)
        assertContentEquals(PAIR, sink.packets.single().payload)
        assertTrue(s.stats.fullyAccounted)
        assertEquals(0, s.quality.decodedFrames)
    }

    @Test
    fun mutatingTheCallersArrayAfterSubmitChangesNothing() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        val buffer = PAIR.copyOf()
        e.submit(buffer)
        buffer.fill(0x7F)
        e.submit(buffer)
        e.stop()
        assertContentEquals(PAIR, sink.packets[0].payload)
        assertContentEquals(ByteArray(PAIR.size) { 0x7F }, sink.packets[1].payload)
    }

    @Test
    fun acceptedPacketsKeepTheirOrderAndUniqueLocalIds() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        val payloads = (0 until 50).map { "0,0,0,1,0,0,0,${it + 1}".toByteArray() }
        payloads.forEach { e.submit(it) }
        e.stop()
        assertEquals((0L until 50), sink.packets.map { it.packetId }.let { it.first()..it.last() })
        assertEquals(50, sink.packets.map { it.packetId }.toSet().size)
        sink.packets.forEachIndexed { i, p -> assertContentEquals(payloads[i], p.payload) }
        assertEquals(sink.packets.map { it.packetId }, sink.samples.map { it.packetId })
        assertTrue(sink.packets.map { it.receivedAtNanos }.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test
    fun stopDrainsEverythingAlreadyAccepted() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(20) { e.submit(PAIR) }
        assertEquals(0, sink.packets.size)
        val s = assertNotNull(e.stop())
        assertEquals(20, sink.packets.size)
        assertEquals(0, s.stats.unprocessed)
    }

    @Test
    fun forcedOverflowDropsTheNewestAndCountsEveryDrop() = runTest {
        val e = engine(RecordingEngineConfig(bufferCapacity = 4))
        val sink = MemorySink()
        e.begin(sink)
        val results = (0 until 20).map { e.submit(PAIR) }
        assertEquals(4, results.count { it == SubmitResult.ACCEPTED })
        assertEquals(16, results.count { it == SubmitResult.DROPPED_BUFFER_FULL })
        assertEquals(List(4) { SubmitResult.ACCEPTED }, results.take(4))
        val s = assertNotNull(e.stop())
        assertEquals(listOf(0L, 1L, 2L, 3L), sink.packets.map { it.packetId })
        assertEquals(20, s.stats.received)
        assertEquals(4, s.stats.enqueued)
        assertEquals(16, s.stats.bufferDrops)
        assertEquals(4, s.stats.maxQueueDepth)
        assertTrue(s.stats.receivedEqualsEnqueuedPlusDrops)
        assertEquals(s.stats.received, s.stats.decoded + s.stats.malformed + s.stats.inconsistent + s.stats.bufferDrops)
        assertTrue(s.stats.fullyAccounted)
        assertEquals(RecordingState.COMPLETED, s.state)
        assertEquals(QualityStatus.REJECTED, s.quality.qualityStatus)
        assertEquals(setOf(QualityFailureReason.BUFFER_DROPS), s.quality.failureReasons)
        assertEquals(16, s.quality.undecodedNotifications)
        assertEquals(20, s.quality.receivedNotifications)
    }

    @Test
    fun aBlockedSinkOverflowsAndEveryDropStaysAccounted() = runTest {
        val e = engine(RecordingEngineConfig(bufferCapacity = 3))
        val sink = MemorySink()
        val gate = CompletableDeferred<Unit>()
        sink.gate = gate
        e.begin(sink)
        e.submit(PAIR)
        runCurrent() // the consumer takes packet 0 and blocks inside the sink
        val results = (0 until 10).map { e.submit(PAIR) }
        assertEquals(3, results.count { it == SubmitResult.ACCEPTED })
        assertEquals(7, results.count { it == SubmitResult.DROPPED_BUFFER_FULL })
        gate.complete(Unit)
        val s = assertNotNull(e.stop())
        assertEquals(11, s.stats.received)
        assertEquals(4, s.stats.decoded)
        assertEquals(7, s.stats.bufferDrops)
        assertTrue(s.stats.fullyAccounted)
        assertEquals(listOf(0L, 1L, 2L, 3L), sink.packets.map { it.packetId })
        assertEquals(setOf(0L, 1L, 2L, 3L), sink.packets.map { it.packetId }.toSet())
    }

    @Test
    fun accountingHoldsForAMixOfOutcomesAndDrops() = runTest {
        val e = engine(RecordingEngineConfig(bufferCapacity = 5))
        e.begin(MemorySink())
        listOf(PAIR, MALFORMED, UPPER_ONLY, FOREARM_ONLY, MALFORMED, PAIR, PAIR, PAIR).forEach { e.submit(it) }
        val s = assertNotNull(e.stop())
        val st = s.stats
        assertEquals(8, st.received)
        assertEquals(st.received, st.enqueued + st.bufferDrops)
        assertEquals(st.received, st.decoded + st.malformed + st.inconsistent + st.bufferDrops)
        assertEquals(3, st.bufferDrops)
        assertEquals(2, st.malformed)
        // The quality object validates its own identity.
        assertEquals(st.received, s.quality.validPackets + s.quality.invalidPackets + s.quality.undecodedNotifications)
    }

    @Test
    fun aFailingSinkEndsTheRecordingAsFailedNeverCompleted() = runTest {
        val e = engine()
        val sink = MemorySink()
        sink.failPacketsFrom = 2
        e.begin(sink)
        repeat(6) { e.submit(PAIR) }
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.FAILED, s.state)
        assertEquals(EventReason.OUTPUT_ERROR, s.record.lifecycle.failureReason)
        assertEquals(CompletionStatus.FAILED, s.quality.completion)
        assertTrue(s.stats.outputErrors >= 1)
        assertEquals(2, sink.packets.size)
        assertTrue(s.stats.unprocessed > 0)
        assertEquals(QualityStatus.REJECTED, s.quality.qualityStatus)
        assertTrue(QualityFailureReason.WRITE_ERRORS in s.quality.failureReasons)
        assertEquals(RecordingState.FAILED, sink.closedWith.single().state)
        assertEquals(RecordingState.FAILED, e.lastSummary.value?.state)
        assertFalse(e.isRecording)
    }

    @Test
    fun aSinkThatFailsToCloseTurnsTheResultIntoFailed() = runTest {
        val e = engine()
        val sink = MemorySink()
        sink.failClose = true
        e.begin(sink)
        e.submit(PAIR)
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.FAILED, s.state)
        assertEquals(1, s.stats.outputErrors)
    }

    @Test
    fun aSinkThatFailsToOpenRejectsTheStartAndFreesTheEngine() = runTest {
        val e = engine()
        val bad = MemorySink()
        bad.failOpen = true
        assertEquals(StartResult.Rejected(StartRejection.SINK_OPEN_FAILED), e.start(syntheticMetadata(), OWNER, bad))
        assertFalse(e.isRecording)
        e.begin(MemorySink())
        assertTrue(e.isRecording)
    }

    @Test
    fun aHungSinkCannotMakeStopWaitForever() = runTest {
        val e = engine(RecordingEngineConfig(drainTimeoutMillis = 100, sinkTimeoutMillis = 100))
        val sink = MemorySink()
        sink.hang = true
        e.begin(sink)
        repeat(5) { e.submit(PAIR) }
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.FAILED, s.state)
        assertTrue(s.stats.unprocessed >= 4)
        assertEquals(5, s.stats.received)
        assertEquals(s.stats.received, s.quality.validPackets + s.quality.invalidPackets + s.quality.undecodedNotifications)
        assertTrue(QualityFailureReason.UNPROCESSED_NOTIFICATIONS in s.quality.failureReasons)
        // The engine is free again and the new session sees nothing of the old one.
        val next = MemorySink()
        e.begin(next)
        e.submit(UPPER_ONLY)
        e.stop()
        assertEquals(1, next.packets.size)
        assertContentEquals(UPPER_ONLY, next.packets.single().payload)
    }

    @Test
    fun aCancelledParentScopeInterruptsAndClosesTheSinkByItself() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val e = RecordingEngine(scope, clock, RecordingEngineConfig(), idGenerator(), laneFactory = { StandardTestDispatcher(testScheduler) })
        val sink = MemorySink()
        e.begin(sink)
        repeat(5) { e.submit(PAIR) }
        scope.cancel()
        runCurrent() // no stop() call anywhere
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR))
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(EventReason.SCOPE_CANCELLED, s.record.lifecycle.interruption?.reason)
        assertEquals(5, s.stats.received)
        assertEquals(5, s.stats.unprocessed)
        assertEquals(0, sink.packets.size)
        assertEquals(1, sink.closedWith.size)
        assertEquals(0, e.abandonedOutputs)
        assertNull(e.stop())
    }

    @Test
    fun submissionsRacingWithStopAreAllAccountedFor() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + Job())
        val e = RecordingEngine(scope, RecordingClock.SYSTEM, RecordingEngineConfig(bufferCapacity = 64), idGenerator())
        val sink = MemorySink()
        e.begin0(sink)
        val accepted = AtomicLong()
        val dropped = AtomicLong()
        val producers =
            (0 until 4).map {
                async(Dispatchers.Default) {
                    while (true) {
                        when (e.submit(PAIR)) {
                            SubmitResult.ACCEPTED -> accepted.incrementAndGet()
                            SubmitResult.DROPPED_BUFFER_FULL -> dropped.incrementAndGet()
                            SubmitResult.REJECTED_NOT_RECORDING -> break
                        }
                    }
                }
            }
        while (accepted.get() < 2000) kotlinx.coroutines.yield()
        val summary = assertNotNull(e.stop())
        producers.awaitAll()
        val st = summary.stats
        assertEquals(RecordingState.COMPLETED, summary.state)
        assertEquals(accepted.get(), st.enqueued)
        assertEquals(dropped.get(), st.bufferDrops)
        assertEquals(st.received, st.enqueued + st.bufferDrops)
        assertTrue(st.fullyAccounted)
        assertEquals(st.decoded, sink.packets.size.toLong())
        assertEquals(st.decoded, sink.packets.map { it.packetId }.toSet().size.toLong())
        assertEquals(st.decoded, sink.samples.size.toLong())
        scope.cancel()
    }

    private suspend fun RecordingEngine.begin0(sink: MemorySink) = assertIs<StartResult.Started>(start(syntheticMetadata(), OWNER, sink))

    @Test
    fun interruptKeepsAcceptedDataAndRecordsWhy() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(4) { e.submit(PAIR) }
        clock.advanceMillis(500)
        val s = assertNotNull(e.interrupt(EventReason.SENSOR_LOST))
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(EventReason.SENSOR_LOST, s.record.lifecycle.interruption?.reason)
        assertEquals(4, sink.packets.size)
        assertEquals(CompletionStatus.INTERRUPTED, s.quality.completion)
        assertTrue(QualityFailureReason.INTERRUPTED in s.quality.failureReasons)
        assertEquals(RecordingEventType.RECORDING_INTERRUPTED, sink.events.last().type)
        assertEquals(EventReason.SENSOR_LOST, sink.events.last().reason)
        assertEquals(500_000_000L, s.stats.durationNanos)
    }

    @Test
    fun releaseInterruptsAndBlocksFurtherStarts() = runTest {
        val e = engine()
        e.begin(MemorySink())
        e.release()
        assertEquals(RecordingState.INTERRUPTED, e.lastSummary.value?.state)
        assertEquals(StartResult.Rejected(StartRejection.ENGINE_RELEASED), e.start(syntheticMetadata(), OWNER, MemorySink()))
    }

    @Test
    fun ownerChangeInterruptsButKeepsAcceptedPackets() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        repeat(2) { e.submit(PAIR) }
        e.ownerChanged(OWNER.ownerAccountRef) // same owner: nothing happens
        assertTrue(e.isRecording)
        e.ownerChanged("another-account")
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR))
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(EventReason.ACCOUNT_CHANGED, s.record.lifecycle.interruption?.reason)
        assertEquals(2, sink.packets.size)
    }

    @Test
    fun researchRecordingNeedsCurrentRecordingAuthorization() = runTest {
        val e = engine()
        val metadata = researchMetadata() // its stored consent says "granted"; that is not trusted
        assertTrue(metadata.research.isGranted)
        val none = MemorySink()
        assertEquals(StartResult.Rejected(StartRejection.NOT_AUTHORIZED, DenyReason.NO_CURRENT_AUTHORIZATION), e.start(metadata, OWNER, none))
        assertNull(none.opened)
        assertEquals(
            StartResult.Rejected(StartRejection.NOT_AUTHORIZED, DenyReason.AUTHORIZATION_WITHDRAWN),
            e.start(metadata, OWNER, MemorySink(), currentAuth(status = AuthorizationStatus.WITHDRAWN)),
        )
        assertEquals(
            StartResult.Rejected(StartRejection.NOT_AUTHORIZED, DenyReason.INSUFFICIENT_SCOPE),
            e.start(metadata, OWNER, MemorySink(), currentAuth(setOf(ResearchPermission.EXPORT_TRANSFER, ResearchPermission.AI_TRAINING))),
        )
        assertEquals(
            StartResult.Rejected(StartRejection.NOT_AUTHORIZED, DenyReason.AUTHORIZATION_EXPIRED),
            e.start(metadata, OWNER, MemorySink(), currentAuth(expires = clock.utc)),
        )
        assertFalse(e.isRecording)
        e.begin(MemorySink(), metadata, currentAuth())
        assertTrue(e.isRecording)
    }

    @Test
    fun recordingPermissionDoesNotAllowExportOrTraining() = runTest {
        val e = engine()
        e.begin(MemorySink(), researchMetadata(), currentAuth())
        val summary = assertNotNull(e.stop())
        val auth = currentAuth()
        for (op in listOf(ResearchOperation.MANUAL_EXPORT, ResearchOperation.REMOTE_UPLOAD, ResearchOperation.AI_TRAINING)) {
            val decision = ResearchTransferPolicy.evaluate(ResearchOperationRequest(summary.record.metadata, op, clock.utc, auth))
            assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), decision, op.name)
        }
        assertEquals(RecordingTransfer.LOCAL, summary.record.transfer)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, summary.record.transfer.eligibility)
    }

    @Test
    fun withdrawalDuringRecordingStopsCollectionAndDiscardsUnprocessedPackets() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(3) { e.submit(PAIR) }
        runCurrent()
        assertEquals(3, sink.packets.size)
        repeat(2) { e.submit(PAIR) } // accepted, not yet processed
        e.updateAuthorization(currentAuth(status = AuthorizationStatus.WITHDRAWN))
        assertFalse(e.isRecording)
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR))
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(EventReason.AUTHORIZATION_WITHDRAWN, s.record.lifecycle.interruption?.reason)
        assertEquals(3, sink.packets.size, "packets accepted before the withdrawal but not yet processed are discarded")
        assertEquals(2, s.stats.unprocessed)
        assertEquals(5, s.stats.received)
        assertEquals(1, sink.closedWith.size)
        assertNull(e.stop())
    }

    @Test
    fun expiryStopsResearchCollectionWithoutAnyUpdate() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth(expires = clock.utc + 1_000))
        e.submit(PAIR)
        runCurrent()
        clock.advanceMillis(1_001)
        e.submit(PAIR)
        runCurrent()
        val s = assertNotNull(e.lastSummary.value)
        assertEquals(EventReason.AUTHORIZATION_EXPIRED, s.record.lifecycle.interruption?.reason)
        assertEquals(1, sink.packets.size)
    }

    @Test
    fun withdrawalWhileStoppingTurnsTheStopIntoAnInterruption() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink, researchMetadata(), currentAuth())
        repeat(3) { e.submit(PAIR) }
        e.updateAuthorization(null)
        val s = assertNotNull(e.stop())
        assertEquals(RecordingState.INTERRUPTED, s.state)
        assertEquals(0, sink.packets.size)
    }

    @Test
    fun syntheticAndClinicalRecordingsStaySeparateAndNeedNoResearchAuthorization() = runTest {
        val e = engine()
        e.begin(MemorySink(), syntheticMetadata())
        val synthetic = assertNotNull(e.stop())
        val clinicalMetadata = researchMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE, research = ResearchAuthorization())
        e.begin(MemorySink(), clinicalMetadata)
        val clinical = assertNotNull(e.stop())
        assertEquals(DataOrigin.SYNTHETIC, synthetic.record.metadata.origin)
        assertEquals(Source.SIMULATOR, synthetic.record.metadata.sensorSource)
        assertEquals(DataOrigin.ROUTINE_CLINICAL_CARE, clinical.record.metadata.origin)
        assertEquals(RecordingTransfer.LOCAL, clinical.record.transfer)
        val export = { m: RecordingMetadata, op: ResearchOperation -> ResearchTransferPolicy.evaluate(ResearchOperationRequest(m, op, clock.utc, currentAuth(ResearchPermission.entries.toSet()))) }
        assertEquals(PolicyDecision.Allow(ResearchOperation.MANUAL_EXPORT, ExportLabel.SYNTHETIC_DATA), export(synthetic.record.metadata, ResearchOperation.MANUAL_EXPORT))
        assertFalse(export(synthetic.record.metadata, ResearchOperation.AI_TRAINING).isAllowed)
        assertFalse(export(clinical.record.metadata, ResearchOperation.MANUAL_EXPORT).isAllowed)
        // A research recording cannot be made to look synthetic or the reverse.
        assertFailsWith<IllegalArgumentException> { syntheticMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE) }
    }

    @Test
    fun durationAndReceiveFrequencyUseTheObservationWindow() = runTest {
        val e = engine()
        e.begin(MemorySink())
        repeat(20) {
            clock.advanceMillis(50)
            e.submit(PAIR)
        }
        val s = assertNotNull(e.stop())
        assertEquals(1_000_000_000L, s.quality.durationNanos)
        assertEquals(20.0, s.quality.receivedNotificationHz!!, 1e-9)
        assertEquals(20.0, s.quality.decodedFrameHz!!, 1e-9)
        assertEquals(50_000_000L, s.quality.maxReceiveGapNanos)
        assertNull(s.quality.sensorPacketLoss)
        assertNull(s.quality.synchronizationErrorNanos)
    }

    @Test
    fun noGapIsReportedWithFewerThanTwoNotifications() = runTest {
        val e = engine()
        e.begin(MemorySink())
        e.submit(PAIR)
        assertNull(assertNotNull(e.stop()).quality.maxReceiveGapNanos)
    }

    @Test
    fun anOldSessionNeverContaminatesTheNextOne() = runTest {
        val e = engine()
        val a = MemorySink()
        e.begin(a)
        repeat(3) { e.submit("0,0,0,1,0,0,0,1".toByteArray()) }
        e.stop()
        assertEquals(SubmitResult.REJECTED_NOT_RECORDING, e.submit(PAIR)) // late callback, between sessions
        val b = MemorySink()
        val idB = e.begin(b).recordingId
        repeat(2) { e.submit(UPPER_ONLY) }
        val s = assertNotNull(e.stop())
        assertEquals(2, s.stats.received)
        assertTrue(b.packets.all { it.recordingId == idB && it.payload.contentEquals(UPPER_ONLY) })
        assertEquals(listOf(0L, 1L), b.packets.map { it.packetId })
        assertEquals(3, a.packets.size)
        assertTrue(b.events.all { it.recordingId == idB })
    }

    @Test
    fun eventsAreWrittenInOrderWithTheEnginesClocks() = runTest {
        val e = engine()
        val sink = MemorySink()
        e.begin(sink)
        assertTrue(e.recordEvent(RecordingEventType.EXERCISE_STARTED))
        clock.advanceMillis(10)
        assertTrue(e.recordEvent(RecordingEventType.REPETITION_STARTED, repetitionIndex = 0))
        assertTrue(e.recordEvent(RecordingEventType.SENSOR_DISCONNECTED, reason = EventReason.SENSOR_LOST))
        assertFailsWith<IllegalArgumentException> { e.recordEvent(RecordingEventType.REPETITION_COMPLETED) }
        val s = assertNotNull(e.stop())
        assertEquals(
            listOf(RecordingEventType.RECORDING_STARTED, RecordingEventType.EXERCISE_STARTED, RecordingEventType.REPETITION_STARTED, RecordingEventType.SENSOR_DISCONNECTED, RecordingEventType.RECORDING_STOPPED),
            sink.events.map { it.type },
        )
        assertEquals(sink.events.map { it.index }.sorted(), sink.events.map { it.index })
        assertEquals(1, s.stats.disconnections)
        assertEquals(1, s.quality.disconnections)
        assertEquals(10_000_000L, sink.events[2].atMonotonicNanos - sink.events[1].atMonotonicNanos)
    }

    @Test
    fun publishedStatisticsAreThrottled() = runTest {
        val e = engine(RecordingEngineConfig(statsIntervalNanos = 250_000_000))
        var emissions = 0
        val collector = launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) { e.stats.collect { emissions++ } }
        e.begin(MemorySink())
        repeat(200) {
            e.submit(PAIR)
            clock.advanceMillis(1) // 200 ms in all: less than one interval
        }
        runCurrent()
        assertTrue(emissions <= 4, "emissions=$emissions")
        assertEquals(200, e.snapshot().received)
        e.stop()
        collector.cancel()
        assertEquals(200, e.stats.value.received)
        assertEquals(RecordingState.COMPLETED, e.stats.value.lifecycle.state)
    }
}

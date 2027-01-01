@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Deterministic accounting scenarios in virtual time. They prove the engine's bookkeeping and
 * queue behavior under a steady schedule. They are NOT device benchmarks: they say nothing about
 * real Bluetooth timing, CPU load, or storage speed.
 */
class RecordingEngineScenarioTest {
    private suspend fun TestScope.scenario(
        notifications: Int,
        periodMillis: Long,
    ) {
        val sink = MemorySink()
        val engine = RecordingEngine(backgroundScope, SchedulerClock(testScheduler), RecordingEngineConfig(bufferCapacity = 512), idGenerator(), laneFactory = { StandardTestDispatcher(testScheduler) })
        assertIs<StartResult.Started>(engine.start(syntheticMetadata(), OWNER, sink))
        repeat(notifications) {
            assertEquals(SubmitResult.ACCEPTED, engine.submit(PAIR))
            delay(periodMillis) // the consumer runs while virtual time passes
        }
        val summary = assertNotNull(engine.stop())
        val st = summary.stats
        val q = summary.quality
        val hz = 1000.0 / periodMillis

        assertEquals(RecordingState.COMPLETED, summary.state)
        assertEquals(notifications.toLong(), st.received)
        assertEquals(notifications.toLong(), st.enqueued)
        assertEquals(0, st.bufferDrops)
        assertEquals(notifications.toLong(), st.decoded)
        assertEquals(0, st.malformed + st.inconsistent + st.processingErrors + st.outputErrors + st.unprocessed)
        assertTrue(st.fullyAccounted)
        assertEquals(notifications.toLong(), st.upperReadings)
        assertEquals(notifications.toLong(), st.forearmReadings)
        assertEquals(notifications.toLong(), st.bothSensorFrames)
        assertEquals(notifications, sink.packets.size)
        assertEquals(notifications, sink.samples.size)
        assertEquals((0 until notifications).map { it.toLong() }, sink.packets.map { it.packetId })
        assertEquals(1, st.maxQueueDepth, "the consumer keeps up: at most one item is ever waiting")
        assertEquals(notifications * periodMillis * 1_000_000L, q.durationNanos)
        assertEquals(periodMillis * 1_000_000L, q.maxReceiveGapNanos)
        assertEquals(hz, q.receivedNotificationHz!!, 1e-9)
        assertEquals(hz, q.decodedFrameHz!!, 1e-9)
        assertEquals(0.0, q.invalidNotificationPercent!!, 0.0)
        assertEquals(QualityStatus.NOT_ASSESSED, q.qualityStatus)
        assertNull(q.sensorPacketLoss)
        assertNull(q.synchronizationErrorNanos)
    }

    @Test
    fun thirtySecondsAt20Hz() = runTest { scenario(600, 50) }

    @Test
    fun thirtySecondsAt50Hz() = runTest { scenario(1_500, 20) }

    @Test
    fun tenMinutesAt50Hz() = runTest { scenario(30_000, 20) }
}

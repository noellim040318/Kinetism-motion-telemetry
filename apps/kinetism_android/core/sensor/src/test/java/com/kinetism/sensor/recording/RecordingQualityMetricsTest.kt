package com.kinetism.sensor.recording

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingQualityMetricsTest {
    private val twoSeconds = 2_000_000_000L

    private val q =
        RecordingQuality(
            receivedNotifications = 100,
            validPackets = 90,
            invalidPackets = 10,
            decodedFrames = 90,
            upperReadings = 80,
            forearmReadings = 70,
            bothSensorFrames = 60,
            bufferDrops = 5,
            durationNanos = twoSeconds,
        )

    @Test
    fun receiptRateAndDecodedFrameRateAreSeparate() {
        assertEquals(50.0, q.receivedNotificationHz!!, 1e-9)
        assertEquals(45.0, q.decodedFrameHz!!, 1e-9)
    }

    @Test
    fun eachSensorAndPairedRateHasItsOwnNumerator() {
        assertEquals(40.0, q.upperArmReadingHz!!, 1e-9)
        assertEquals(35.0, q.forearmReadingHz!!, 1e-9)
        assertEquals(30.0, q.bothSensorsPresentHz!!, 1e-9)
    }

    @Test
    fun invalidNotificationPercentUsesReceivedNotificationsOnly() {
        assertEquals(10.0, q.invalidNotificationPercent!!, 1e-9)
        // Buffer drops and sensor packet loss do not enter it.
        assertEquals(10.0, q.copy(bufferDrops = 50, sensorPacketLoss = PerSensor(9L, 9L)).invalidNotificationPercent!!, 1e-9)
        assertEquals(100.0, RecordingQuality(receivedNotifications = 4, invalidPackets = 4).invalidNotificationPercent!!, 1e-9)
    }

    @Test
    fun missingOrZeroDurationGivesNullRatesNotNanOrInfinity() {
        for (duration in listOf(null, 0L)) {
            val r = q.copy(durationNanos = duration)
            listOf(r.receivedNotificationHz, r.decodedFrameHz, r.upperArmReadingHz, r.forearmReadingHz, r.bothSensorsPresentHz).forEach { assertNull(it) }
            assertEquals(10.0, r.invalidNotificationPercent!!, 1e-9)
        }
    }

    @Test
    fun zeroNotificationsGiveZeroRatesAndUnknownPercent() {
        val empty = RecordingQuality(durationNanos = twoSeconds)
        assertEquals(0.0, empty.receivedNotificationHz)
        assertEquals(0.0, empty.decodedFrameHz)
        assertNull(empty.invalidNotificationPercent)
        assertNull(RecordingQuality().invalidNotificationPercent)
    }

    @Test
    fun ratesStayFiniteForTinyDurations() {
        val r = q.copy(durationNanos = 1)
        assertTrue(r.receivedNotificationHz!!.isFinite())
    }

    @Test
    fun noRateImpliesSynchronizationOrAcquisitionFrequency() {
        assertEquals(30.0, q.bothSensorsPresentHz!!, 1e-9)
        assertNull(q.synchronizationErrorNanos)
        assertNull(q.sensorPacketLoss)
    }

    @Suppress("DEPRECATION")
    @Test
    fun oldNameStillMeansDecodedFrameRate() {
        assertEquals(q.decodedFrameHz, q.observedReceiveHz)
    }
}

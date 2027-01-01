package com.kinetism.sensor.recording

import android.os.SystemClock
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidRecordingClockTest {
    @Test
    fun followsElapsedRealtime() {
        val before = AndroidRecordingClock.monotonicNanos()
        assertEquals(SystemClock.elapsedRealtimeNanos(), before)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertEquals(5_000_000_000L, AndroidRecordingClock.monotonicNanos() - before)
    }
}

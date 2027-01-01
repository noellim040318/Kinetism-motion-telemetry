package com.kinetism.sensor.recording

import android.os.SystemClock

/**
 * The recording clock on a phone. `elapsedRealtimeNanos` keeps counting while the device
 * sleeps, so durations and receive gaps are not shortened as `System.nanoTime` would shorten
 * them. Its values are not comparable with `System.nanoTime` (used by `SensorLink` and
 * `BleSource`): every recording timestamp must come from one recording clock.
 */
object AndroidRecordingClock : RecordingClock {
    override fun monotonicNanos(): Long = SystemClock.elapsedRealtimeNanos()

    override fun utcMillis(): Long = System.currentTimeMillis()
}

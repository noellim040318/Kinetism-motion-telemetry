package com.kinetism.sensor.recording

/** Time source of the recording engine, injected so tests control it. */
interface RecordingClock {
    /** Monotonic clock in nanoseconds. Only differences are meaningful. */
    fun monotonicNanos(): Long

    /** Wall-clock UTC time in milliseconds since the epoch. */
    fun utcMillis(): Long

    companion object {
        val SYSTEM: RecordingClock =
            object : RecordingClock {
                override fun monotonicNanos(): Long = System.nanoTime()

                override fun utcMillis(): Long = System.currentTimeMillis()
            }
    }
}

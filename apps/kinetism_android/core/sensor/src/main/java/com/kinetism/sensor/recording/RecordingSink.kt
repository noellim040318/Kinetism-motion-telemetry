package com.kinetism.sensor.recording

/**
 * Destination of one recording, written by the engine's single consumer coroutine, so calls
 * never overlap and arrive in order: [open], then writes, then exactly one [close].
 *
 * Every call may suspend and may throw (for example `IOException`). A throw is an output
 * error: the engine stops writing, ends the recording as FAILED and never reports success.
 * Calls must be cancellable: the engine cancels a write that exceeds its time limit.
 *
 * The engine never keeps a whole session in memory; a production sink (Task 2.4) writes each
 * item as it arrives.
 */
interface RecordingSink {
    /** Called once before anything else, with the session metadata and the RECORDING lifecycle. */
    suspend fun open(record: RecordingRecord)

    suspend fun writePacket(packet: RawSensorPacket)

    suspend fun writeSample(sample: DecodedSensorSample)

    suspend fun writeEvent(event: RecordingEvent)

    /**
     * Called once at the end, whether the recording completed, was interrupted or failed. The
     * summary holds the final lifecycle, statistics and quality. If this call fails, the engine
     * reports FAILED even though the sink already saw a summary.
     */
    suspend fun close(summary: RecordingSummary)
}

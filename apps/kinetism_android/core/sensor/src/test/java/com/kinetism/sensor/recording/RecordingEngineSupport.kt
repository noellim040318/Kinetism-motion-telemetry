package com.kinetism.sensor.recording

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestCoroutineScheduler
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Clock that only moves when the test says so. */
internal class TestClock(
    var nanos: Long = 1_000_000_000L,
    var utc: Long = 1_700_000_000_000L,
) : RecordingClock {
    override fun monotonicNanos() = nanos

    override fun utcMillis() = utc

    fun advanceMillis(ms: Long) {
        nanos += ms * 1_000_000
        utc += ms
    }
}

/** Virtual-time clock: reads the test scheduler, so `delay` moves it. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SchedulerClock(
    private val scheduler: TestCoroutineScheduler,
) : RecordingClock {
    override fun monotonicNanos() = 1_000_000_000L + scheduler.currentTime * 1_000_000
    override fun utcMillis() = 1_700_000_000_000L + scheduler.currentTime
}

/** Test-only sink that keeps everything in memory and can be told to fail, block or hang. */
internal class MemorySink : RecordingSink {
    val packets = CopyOnWriteArrayList<RawSensorPacket>()
    val samples = CopyOnWriteArrayList<DecodedSensorSample>()
    val events = CopyOnWriteArrayList<RecordingEvent>()
    val closedWith = CopyOnWriteArrayList<RecordingSummary>()

    @Volatile var opened: RecordingRecord? = null

    @Volatile var failOpen = false

    @Volatile var failClose = false

    /** Fail every packet write from this 0-based write number on. */
    @Volatile var failPacketsFrom = -1

    /** When set, packet writes wait for it: a slow or blocked destination. */
    @Volatile var gate: CompletableDeferred<Unit>? = null

    /** Packet writes never finish, but can be cancelled. */
    @Volatile var hang = false

    /** The sink's `close` never finishes, but can be cancelled. */
    @Volatile var hangClose = false

    /** The closing event write never finishes, but can be cancelled. */
    @Volatile var hangClosingEvent = false

    /**
     * When set, a packet write blocks its thread on this latch the way a stuck filesystem call
     * would: coroutine cancellation cannot interrupt it. Tests must count it down in `finally`.
     */
    @Volatile var blockingLatch: CountDownLatch? = null
    val entered = CountDownLatch(1)
    private val writes = AtomicInteger()

    override suspend fun open(record: RecordingRecord) {
        if (failOpen) throw IOException("open failed")
        opened = record
    }

    override suspend fun writePacket(packet: RawSensorPacket) {
        if (hang) awaitCancellation()
        blockingLatch?.let {
            entered.countDown()
            it.await()
        }
        gate?.await()
        if (failPacketsFrom >= 0 && writes.getAndIncrement() >= failPacketsFrom) throw IOException("disk full")
        packets += packet
    }

    override suspend fun writeSample(sample: DecodedSensorSample) {
        samples += sample
    }

    override suspend fun writeEvent(event: RecordingEvent) {
        if (hangClosingEvent && event.type != RecordingEventType.RECORDING_STARTED) awaitCancellation()
        events += event
    }

    override suspend fun close(summary: RecordingSummary) {
        if (hangClose) awaitCancellation()
        closedWith += summary
        if (failClose) throw IOException("close failed")
    }
}

internal val PAIR = "0,0,0,1,0,0,0,1".toByteArray()
internal val UPPER_ONLY = "0,0,0,1,0,0,0,0".toByteArray()
internal val FOREARM_ONLY = "0,0,0,0,0,0,0,1".toByteArray()
internal val MALFORMED = "1,2,3".toByteArray()

internal fun idGenerator(): () -> UUID {
    val n = AtomicInteger()
    return { UUID.fromString("10000000-0000-4000-8000-%012d".format(n.incrementAndGet())) }
}

internal fun currentAuth(
    permissions: Set<ResearchPermission> = setOf(ResearchPermission.RECORDING),
    status: AuthorizationStatus = AuthorizationStatus.GRANTED,
    expires: Long? = null,
) = CurrentResearchAuthorization(PARTICIPANT, ref("consent-now"), status, permissions, expiresAtUtcMillis = expires)

internal val OWNER = RecordingOwnership("acct-test-1")

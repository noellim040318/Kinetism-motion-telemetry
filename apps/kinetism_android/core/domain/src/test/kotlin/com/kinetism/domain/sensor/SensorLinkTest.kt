package com.kinetism.domain.sensor

import com.kinetism.domain.math.Quat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Port of the `sensor/mod.rs` unit tests (link state machine only). */
class SensorLinkTest {
    private var nowNanos = 1_000_000_000L

    private fun link(): SensorLink = SensorLink { nowNanos }

    private fun frame(): SensorFrame = SensorFrame(upper = Quat.IDENTITY, forearm = null)

    private data class Expected(
        val state: LinkState,
        val live: Boolean,
        val busy: Boolean,
        val idle: Boolean,
    )

    @Test
    fun onlyTheActiveSourceChangesStateAndFeedsFrames() {
        val s = link()
        s.reset(Source.WIFI, LinkState.Listening("UDP 4210"))
        s.setState(Source.BLUETOOTH, LinkState.Idle)
        s.push(Source.BLUETOOTH, frame())
        s.invalid(Source.BLUETOOTH, "late packet")
        assertEquals(LinkState.Listening("UDP 4210"), s.state())
        assertEquals(0, s.queuedFrames())
        assertEquals(0L, s.stats().invalidPackets)
        s.push(Source.WIFI, frame())
        assertEquals(1, s.queuedFrames())
        s.reset(Source.SIMULATOR, LinkState.Simulated)
        assertEquals(0L, s.stats().packets, "stats restart for a new source")
        assertEquals(0, s.queuedFrames())
    }

    // Replaces `a_task_that_panics_holding_the_lock_does_not_take_the_link_down`: a JVM
    // monitor is released when its holder throws, so there is no lock poisoning to survive.
    @Test
    fun aTaskThatCrashesHoldingTheLockDoesNotTakeTheLinkDown() {
        val s = link()
        var crash: Throwable? = null
        val task =
            Thread {
                s.atomically {
                    reset(Source.WIFI, LinkState.Listening("UDP 4210"))
                    throw IllegalStateException("simulated sensor task crash while holding the lock")
                }
            }
        task.setUncaughtExceptionHandler { _, e -> crash = e }
        task.start()
        task.join()
        assertIs<IllegalStateException>(crash, "the sensor task crashed")
        assertEquals(
            LinkState.Listening("UDP 4210"),
            s.state(),
            "the state written before the crash is still readable",
        )
        s.push(Source.WIFI, frame())
        assertEquals(1 to 1L, s.queuedFrames() to s.stats().packets, "frames keep flowing after the crash")
    }

    @Test
    fun concurrentProducersAndADrainerLoseNoFrames() {
        val s = SensorLink()
        s.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        val producers = 4
        // 256 frames in all: the bounded queue never has to drop one.
        val perProducer = SensorLink.MAX_QUEUE / producers
        val producing = CountDownLatch(producers)
        val drained = AtomicInteger()
        val drainer =
            thread {
                while (producing.count > 0) drained.addAndGet(s.drain().size)
            }
        val workers =
            List(producers) {
                thread {
                    repeat(perProducer) { s.push(Source.BLUETOOTH, frame()) }
                    producing.countDown()
                }
            }
        workers.forEach { it.join() }
        drainer.join()
        drained.addAndGet(s.drain().size)
        assertEquals(producers * perProducer, drained.get(), "every frame is drained exactly once")
        assertEquals(producers * perProducer.toLong(), s.stats().packets)
    }

    @Test
    fun parsesSourceNames() {
        assertEquals(Source.WIFI, Source.fromKey("WiFi"))
        assertEquals(Source.BLUETOOTH, Source.fromKey("ble"))
        assertEquals(Source.SIMULATOR, Source.fromKey("sim"))
        assertNull(Source.fromKey("usb"))
    }

    @Test
    fun reportsWhichSegmentsAreStreaming() {
        val s = link()
        s.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        // Master without a working IMU relaying a working slave.
        s.push(Source.BLUETOOTH, SensorFrame(upper = null, forearm = Quat.IDENTITY))
        assertFalse(s.stats().upperPresent)
        assertTrue(s.stats().forearmPresent)
        s.push(Source.BLUETOOTH, frame())
        assertTrue(s.stats().upperPresent)
        assertFalse(s.stats().forearmPresent)
    }

    @Test
    fun linkStatesChooseConnectMenuSpinnerAndRepaint() {
        val name = "Physio_A"
        // (state, live: repaint + measure, busy: spinner, idle: show "Connect sensor")
        val cases =
            listOf(
                Expected(LinkState.Idle, live = false, busy = false, idle = true),
                Expected(LinkState.Error("No Bluetooth adapter"), live = false, busy = false, idle = true),
                Expected(LinkState.Scanning, live = false, busy = true, idle = false),
                Expected(LinkState.Connecting(name), live = false, busy = true, idle = false),
                Expected(LinkState.Reconnecting(name), live = false, busy = true, idle = false),
                Expected(LinkState.Listening("UDP 4210"), live = false, busy = true, idle = false),
                Expected(LinkState.Streaming(name), live = true, busy = false, idle = false),
                Expected(LinkState.Simulated, live = true, busy = false, idle = false),
                Expected(LinkState.NoData(name), live = false, busy = false, idle = false),
            )
        for (case in cases) {
            val state = case.state
            assertEquals(
                listOf(case.live, case.busy, case.idle),
                listOf(state.isLive(), state.isBusy(), state.isIdle()),
                "$state",
            )
        }
    }

    @Test
    fun theFollowedWifiBoardIsReportedUntilTheSourceChanges() {
        val board = "192.168.1.20"
        val s = link()
        s.reset(Source.BLUETOOTH, LinkState.Scanning)
        s.followWifi(board)
        assertNull(s.stats().wifiSender, "only while Wi-Fi is the source")
        s.reset(Source.WIFI, LinkState.Listening("UDP 4210"))
        s.followWifi(board)
        s.setState(Source.WIFI, LinkState.Listening("UDP 4210"))
        assertEquals(board, s.stats().wifiSender, "kept while waiting for the board to return")
        s.reset(Source.WIFI, LinkState.Listening("UDP 4210"))
        assertNull(s.stats().wifiSender, "cleared on reconnect")
    }

    @Test
    fun activeSourceTracksInvalidPacketsWifiStatusAndBoundedQueue() {
        val s = link()
        s.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        s.invalid(Source.BLUETOOTH, "expected 8 values, got 3")
        assertEquals(1L, s.stats().invalidPackets)
        assertEquals("expected 8 values, got 3", s.stats().lastInvalid)

        val packet =
            Kin1Packet(
                flags = Kin1.FLAG_SENSOR_OK,
                sequence = 1,
                timestampMs = 0,
                quaternion = Quat.IDENTITY,
                batteryPercent = 76,
                accuracy = 2,
                sampleRateHz = 100.0f,
            )
        s.noteWifi(packet, true)
        assertEquals(
            0L to null,
            s.stats().packets to s.stats().batteryPercent,
            "Wi-Fi status is ignored while Bluetooth is active",
        )

        s.reset(Source.WIFI, LinkState.Listening("UDP 4210"))
        s.push(Source.WIFI, frame())
        s.noteWifi(packet, false)
        s.noteWifi(packet, true)
        assertEquals(2L, s.stats().packets, "forwarded and throttled packets are each counted once")
        assertEquals(1, s.queuedFrames(), "throttled packets are not queued")
        val stats = s.stats()
        assertEquals(Triple(76, 2, 100.0f), Triple(stats.batteryPercent, stats.accuracy, stats.deviceRateHz))

        repeat(SensorLink.MAX_QUEUE + 44) { s.push(Source.WIFI, frame()) }
        assertEquals(SensorLink.MAX_QUEUE, s.queuedFrames(), "an undrained queue keeps only the newest frames")
        assertEquals(2L + SensorLink.MAX_QUEUE + 44, s.stats().packets)
        assertTrue(s.stats().rateHz > 100.0f, "rate ${s.stats().rateHz}")
    }

    @Test
    fun theRateCountsArrivalsOfTheLastTwoSeconds() {
        val s = link()
        s.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        repeat(40) {
            s.push(Source.BLUETOOTH, frame())
            nowNanos += 50_000_000L
        }
        assertEquals(20.0f, s.stats().rateHz, "20 Hz")
        s.push(Source.BLUETOOTH, frame())
        assertEquals(20.5f, s.stats().rateHz, "an arrival exactly 2 s old still counts")
        nowNanos += 10_000_000_000L
        s.push(Source.BLUETOOTH, frame())
        assertEquals(0.5f, s.stats().rateHz, "older arrivals leave the window")
    }

    @Test
    fun simulatedPacketsGoThroughTheBluetoothParser() {
        val s = link()
        s.reset(Source.SIMULATOR, LinkState.Simulated)
        s.pushSimulated(FrameParser.encode(Quat.IDENTITY, null))
        s.pushSimulated("1,2,3")
        val frames = s.drain()
        assertEquals(listOf(nowNanos), frames.map { it.atNanos })
        assertEquals(Quat.IDENTITY, frames[0].frame.upper)
        assertEquals(1L to "expected 8 values, got 3", s.stats().invalidPackets to s.stats().lastInvalid)
        assertTrue(s.drain().isEmpty(), "drained frames are not returned twice")
    }

    @Test
    fun arrivalAgesFollowTheClockAndRestartWithTheSource() {
        var now = 0L
        val link = SensorLink { now }
        link.reset(Source.SIMULATOR, LinkState.Simulated)
        link.pushSimulated("0,0,0,1,0,0,0,1")
        now = 5_000_000_000L
        assertEquals(5_000_000_000L, link.lastNotificationAgeNanos())
        link.pushSimulated("garbage")
        assertEquals(0L, link.lastNotificationAgeNanos())
        assertEquals(5_000_000_000L, link.lastPairedAgeNanos())
        link.pushSimulated("0,0,0,1,0,0,0,0")
        assertEquals(5_000_000_000L, link.lastPairedAgeNanos())
        link.noteNotification(Source.BLUETOOTH, paired = true)
        assertEquals(5_000_000_000L, link.lastPairedAgeNanos(), "another source changes nothing")
        link.reset(Source.SIMULATOR, LinkState.Simulated)
        assertEquals(null, link.lastNotificationAgeNanos())
        assertEquals(null, link.lastPairedAgeNanos())
    }
}

@file:OptIn(ExperimentalCoroutinesApi::class)

package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.SensorFrame
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.BleLinks
import com.kinetism.sensor.RawSensorConnection
import com.kinetism.sensor.RawSensorTap
import com.kinetism.sensor.SensorHub
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/*
 * SYNTHETIC protocol fixtures, fed to the function the GATT notification callback calls.
 * No radio, Nordic library callback or sensor is involved: nothing here verifies hardware.
 */

private const val NAME = "Physio_A"
private const val IDENTITY = "0.000,0.000,0.000,1.000,0.000,0.000,0.000,1.000"
private const val UPPER_ARM_ONLY = "0.000,0.000,0.000,1.000,0.000,0.000,0.000,0.000"

private fun text(value: String) = value.toByteArray(Charsets.UTF_8)

private val FIXTURES: List<ByteArray> =
    listOf(
        text(IDENTITY),
        text("0.259,0.000,0.000,0.966,0.000,0.707,0.000,0.707"),
        text("-0.259,-0.100,-0.200,0.938,-0.500,-0.500,-0.500,-0.500"),
        text("0.001,0.002,0.003,1.000,0.004,0.005,0.006,1.000"),
        text(UPPER_ARM_ONLY),
        text("0.000,0.000,0.000,0.000,0.000,0.000,0.000,1.000"),
        text("0.000,0.000,0.000,0.000,0.000,0.000,0.000,0.000"),
        text("a,b,c,d,e,f,g,h"),
        text("0.000,0.000,0.000,1.000,0.000,0.0"),
        text("1,2,3"),
        ByteArray(0),
        text("NaN,0,0,1,0,0,0,Infinity"),
        byteArrayOf(0xC3.toByte(), 0x28, 0x2C, 0x31),
        text("$IDENTITY \r\n\u0000\u0000"),
    )

private val OWNER_DEMO = RecordingOwner("demo-patient-account", isDemo = true)
private val HARDWARE_REQUEST = EngineeringRecordingRequest(Source.BLUETOOTH)

/** The real hub, BLE receive path, parser, link, controller and engine. */
private class Bench(
    test: TestScope,
    debuggable: Boolean = true,
    val clock: TestClock = TestClock(),
    newSink: (() -> RecordingSink)? = null,
) {
    /** Never advanced: the hub's scan and connect coroutine does not run. */
    val hub = SensorHub(RuntimeEnvironment.getApplication(), CoroutineScope(StandardTestDispatcher()))
    val memory = MemorySink()
    var openGate: CompletableDeferred<Unit>? = null
    private val dispatcher = StandardTestDispatcher(test.testScheduler)
    var failClock = false
    private val recordingClock =
        object : RecordingClock {
            override fun monotonicNanos() = if (failClock) error("clock failed") else clock.monotonicNanos()

            override fun utcMillis() = clock.utcMillis()
        }

    val controller =
        RecordingController(
            parentScope = CoroutineScope(dispatcher + SupervisorJob()),
            policy = RecordingPolicy(debuggable),
            appVersion = "1.0.0",
            newSink = {
                newSink?.invoke() ?: object : RecordingSink by memory {
                    override suspend fun open(record: RecordingRecord) {
                        openGate?.await()
                        memory.open(record)
                    }
                }
            },
            clock = recordingClock,
            newRecordingId = idGenerator(),
            laneFactory = { dispatcher },
        )

    val state get() = controller.state.value

    lateinit var links: BleLinks

    /** What the BLE source does once its GATT link is up. */
    fun gattUp(): Long = links.connected()

    fun connect(): Long {
        hub.connectBluetooth()
        links = hub.bleLinks()
        return gattUp()
    }

    fun receive(
        bytes: ByteArray,
        link: Long,
        from: BleLinks = links,
    ) {
        clock.advanceMillis(40)
        hub.ble.receive(bytes, NAME, from, link)
    }

    fun enable(scope: EngineeringScope = EngineeringScope.NON_PARTICIPANT_HARDWARE) {
        controller.updateOwner(OWNER_DEMO)
        controller.setForeground(true)
        hub.setRawTap(controller.rawTap())
        controller.enableEngineering(scope)
    }

    suspend fun start(): RecordingHandle = assertIs<RecordingStartResult.Started>(controller.start(HARDWARE_REQUEST)).handle
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BleRecordingInputTest {
    @get:Rule
    val folder = TemporaryFolder()

    // ---- Protocol fixtures

    @Test
    fun everyNotificationIsKeptByteForByteAndReadAsTheExistingParserReadsIt() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        FIXTURES.forEach { bench.receive(it.copyOf(), link) }
        val outcome = assertNotNull(bench.controller.stop(handle))

        assertEquals(RecordingState.COMPLETED, outcome.state)
        assertEquals(FIXTURES.size, bench.memory.packets.size)
        FIXTURES.zip(bench.memory.packets).forEach { (sent, stored) ->
            assertContentEquals(sent, stored.payload)
            assertEquals(ParseOutcome.of(sent), stored.parse)
        }
        // Times are those of receipt, on the recording clock.
        assertTrue(bench.memory.packets.zipWithNext().all { (a, b) -> b.receivedAtNanos - a.receivedAtNanos == 40_000_000L })
        val expected = FIXTURES.map { FrameParser.parse(it) }.filterIsInstance<FrameResult.Ok>().map { it.frame }
        val stats = assertNotNull(outcome.stats)
        assertEquals(FIXTURES.size.toLong(), stats.received)
        assertEquals(expected.size.toLong(), stats.decoded)
        assertEquals((FIXTURES.size - expected.size).toLong(), stats.malformed)
        assertEquals(0, stats.inconsistent)
        assertEquals(expected.count { it.upper != null }.toLong(), stats.upperReadings)
        assertEquals(expected.count { it.forearm != null }.toLong(), stats.forearmReadings)
        assertEquals(expected.count { it.upper != null && it.forearm != null }.toLong(), stats.bothSensorFrames)
        // A zero quaternion is an absent sensor, never an identity.
        val upperOnly = bench.memory.samples.single { it.packetId == 4L }
        assertNull(upperOnly.normalized.forearm)
        assertNotNull(upperOnly.normalized.upper)
        assertNull(bench.memory.samples.single { it.packetId == 5L }.normalized.upper)
        assertTrue(bench.memory.samples.none { it.packetId == 6L })
    }

    // ---- Time since the last arrival (runtime diagnostics)

    @Test
    fun onlyPairedFramesRefreshThePairedAge() = runTest {
        val bench = Bench(this)
        val link = bench.connect()
        val ages = bench.hub.link
        assertNull(ages.lastNotificationAgeNanos())

        bench.receive(text("not a frame"), link)
        assertNotNull(ages.lastNotificationAgeNanos())
        assertNull(ages.lastPairedAgeNanos())

        bench.receive(text(UPPER_ARM_ONLY), link)
        assertNull(ages.lastPairedAgeNanos())

        bench.receive(text(IDENTITY), link)
        assertNotNull(ages.lastPairedAgeNanos())
        // Diagnostics take nothing from the tracker's queue.
        assertEquals(2, ages.drain().size)
    }

    @Test
    fun aDroppedOrReplacedLinkStartsTheAgesAgainAndItsLateDataDoesNotRefreshThem() = runTest {
        val bench = Bench(this)
        val first = bench.connect()
        val ages = bench.hub.link
        bench.receive(text(IDENTITY), first)

        bench.links.lost(first)
        assertNull(ages.lastNotificationAgeNanos())
        bench.receive(text(IDENTITY), first)
        assertNull(ages.lastNotificationAgeNanos(), "late data of a lost link")

        val second = bench.gattUp()
        bench.receive(text(IDENTITY), first)
        assertNull(ages.lastPairedAgeNanos(), "late data of the previous link")
        bench.receive(text(IDENTITY), second)
        assertNotNull(ages.lastPairedAgeNanos())

        val replaced = bench.links
        bench.connect()
        assertNull(ages.lastPairedAgeNanos())
        bench.receive(text(IDENTITY), second, from = replaced)
        assertNull(ages.lastNotificationAgeNanos(), "late data of a replaced source")
    }

    @Test
    fun aReusedOrMutatedCallbackBufferDoesNotChangeWhatWasRecorded() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        val buffer = text(IDENTITY)
        val sent =
            List(5) { i ->
                text(IDENTITY).also { it[0] = ('0' + i).code.toByte() }.also {
                    it.copyInto(buffer)
                    bench.receive(buffer, link)
                    buffer.fill('x'.code.toByte())
                }
            }
        bench.controller.stop(handle)
        sent.zip(bench.memory.packets).forEach { (a, b) -> assertContentEquals(a, b.payload) }
        assertEquals(5, bench.memory.packets.size)
    }

    // ---- Tracker parity

    private enum class Mode { DISABLED, ENABLED, TAP_THROWS, SINK_FAILS, BUFFER_OVERFLOWS }

    private data class Tracked(
        val frames: List<SensorFrame>,
        val packets: Long,
        val invalid: Long,
        val lastInvalid: String?,
        val upper: Boolean,
        val forearm: Boolean,
        val state: Any,
    )

    private fun TestScope.track(mode: Mode): Tracked {
        val bench = Bench(this)
        if (mode != Mode.DISABLED) bench.enable()
        val link = bench.connect()
        val gate = CompletableDeferred<Unit>()
        if (mode == Mode.SINK_FAILS) bench.memory.failPacketsFrom = 0
        if (mode == Mode.BUFFER_OVERFLOWS) bench.memory.gate = gate
        if (mode == Mode.TAP_THROWS) bench.hub.setRawTap(RawSensorTap { RawSensorConnection { error("tap failed") } })
        val recording = mode != Mode.DISABLED && mode != Mode.TAP_THROWS
        val start = if (recording) async { bench.start() } else null
        runCurrent()
        val frames = mutableListOf<SensorFrame>()
        repeat(50) {
            FIXTURES.forEach {
                bench.receive(it.copyOf(), link)
                frames += bench.hub.drain().map { timed -> timed.frame }
                if (mode != Mode.BUFFER_OVERFLOWS) runCurrent()
            }
        }
        when (mode) {
            Mode.ENABLED -> assertEquals(50L * FIXTURES.size, bench.controller.stats.value.let { bench.memory.packets.size.toLong() })
            Mode.TAP_THROWS -> assertEquals(50L * FIXTURES.size, bench.hub.tapDiagnostics.value.notificationFailures)
            Mode.SINK_FAILS -> assertEquals(RecordingState.FAILED, bench.state.lastOutcome?.state)
            else -> Unit
        }
        val stats = bench.hub.link.stats()
        val result = Tracked(frames, stats.packets, stats.invalidPackets, stats.lastInvalid, stats.upperPresent, stats.forearmPresent, bench.hub.link.state())
        if (mode == Mode.BUFFER_OVERFLOWS) {
            gate.complete(Unit)
            advanceUntilIdle()
            val handle = assertNotNull(start).getCompleted()
            val stop = async { bench.controller.stop(handle) }
            advanceUntilIdle()
            val outcome = assertNotNull(stop.getCompleted())
            assertTrue(assertNotNull(outcome.stats).bufferDrops > 0)
            assertEquals(QualityStatus.REJECTED, outcome.quality?.qualityStatus)
        }
        return result
    }

    @Test
    fun theTrackerSeesTheSameInputWhateverTheRecorderDoes() = runTest {
        val baseline = track(Mode.DISABLED)
        val valid = FIXTURES.count { FrameParser.parse(it) is FrameResult.Ok }
        assertEquals(50 * valid, baseline.frames.size)
        assertEquals(50L * (FIXTURES.size - valid), baseline.invalid)
        for (mode in Mode.entries - Mode.DISABLED) assertEquals(baseline, track(mode), mode.name)
    }

    // ---- Connection lifecycle

    private fun assertDisconnected(bench: Bench) {
        assertEquals(RecordingState.INTERRUPTED, bench.state.lastOutcome?.state)
        assertEquals(EventReason.SENSOR_LOST, bench.state.lastOutcome?.reason)
    }

    @Test
    fun nothingStartsByItselfAndAStartNeedsALiveLink() = runTest {
        val bench = Bench(this)
        bench.enable()
        bench.hub.connectBluetooth()
        assertEquals(RecordingStartResult.Rejected(RecordingRejection.SOURCE_MISMATCH), bench.controller.start(HARDWARE_REQUEST))
        bench.links = bench.hub.bleLinks()
        val link = bench.gattUp()
        bench.receive(text(IDENTITY), link)
        advanceUntilIdle()
        assertEquals(ControllerPhase.IDLE, bench.state.phase)
        assertNull(bench.memory.opened)
        bench.start()
    }

    @Test
    fun aSnapshotIsCurrentWhenThePublishedCountersAreNot() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        bench.start()
        bench.receive(text(IDENTITY), link)
        advanceUntilIdle()
        // Within the publishing interval, and then silence: nothing publishes this one.
        bench.links.notification(link, text(IDENTITY))
        advanceUntilIdle()

        assertTrue(bench.controller.stats.value.decoded < 2)
        assertEquals(2, bench.controller.snapshot().received)
        assertEquals(2, bench.controller.snapshot().decoded)
    }

    @Test
    fun aDroppedLinkInterruptsAndReconnectingResumesNothing() = runTest {
        val bench = Bench(this)
        bench.enable()
        val first = bench.connect()
        bench.start()
        bench.receive(text(IDENTITY), first)
        bench.links.lost(first)
        bench.receive(text(IDENTITY), first)
        advanceUntilIdle()

        assertDisconnected(bench)
        assertEquals(1, bench.memory.packets.size)
        assertEquals(1, bench.state.lastOutcome?.stats?.disconnections)
        assertTrue(bench.memory.events.any { it.type == RecordingEventType.SENSOR_DISCONNECTED })

        // The same device again: a new link, no recording until asked.
        val second = bench.gattUp()
        bench.receive(text(IDENTITY), second)
        advanceUntilIdle()
        assertEquals(ControllerPhase.IDLE, bench.state.phase)
        assertEquals(1, bench.memory.packets.size)

        bench.start()
        bench.receive(text("1,2,3"), first)
        bench.links.lost(first)
        bench.receive(text(UPPER_ARM_ONLY), second)
        runCurrent()
        assertEquals(ControllerPhase.ACTIVE, bench.state.phase)
        assertEquals(2, bench.memory.packets.size)
        assertContentEquals(text(UPPER_ARM_ONLY), bench.memory.packets[1].payload)
    }

    @Test
    fun aReplacedBluetoothRunCanNeitherReportALinkNorFeedTheNextOne() = runTest {
        val bench = Bench(this)
        bench.enable()
        val old = bench.connect()
        val oldLinks = bench.links
        val new = bench.connect()
        bench.start()
        assertEquals(0, oldLinks.connected())
        oldLinks.lost(old)
        bench.receive(text(IDENTITY), old, oldLinks)
        bench.receive(text(IDENTITY), new)
        runCurrent()
        assertEquals(ControllerPhase.ACTIVE, bench.state.phase)
        assertEquals(1, bench.memory.packets.size)
    }

    @Test
    fun aDropWhileStartingCancelsTheStart() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        bench.openGate = CompletableDeferred()
        val start = async { bench.controller.start(HARDWARE_REQUEST) }
        runCurrent()
        bench.receive(text(IDENTITY), link)
        bench.links.lost(link)
        bench.openGate?.complete(Unit)
        advanceUntilIdle()
        assertEquals(RecordingStartResult.Rejected(RecordingRejection.START_INVALIDATED), start.getCompleted())
        assertDisconnected(bench)
        assertTrue(bench.memory.packets.isEmpty())
    }

    @Test
    fun sourceSwitchDisablementAndAccountLossEndTheRecording() = runTest {
        val cases: List<Pair<EventReason, Bench.() -> Unit>> =
            listOf(
                EventReason.SENSOR_LOST to { hub.startSimulator() },
                EventReason.SENSOR_LOST to { hub.disconnect() },
                EventReason.USER_REQUEST to { controller.disableEngineering() },
                EventReason.ACCOUNT_CHANGED to { controller.invalidateOwner() },
            )
        for ((reason, act) in cases) {
            val bench = Bench(this)
            bench.enable()
            val link = bench.connect()
            bench.start()
            bench.act()
            bench.receive(text(IDENTITY), link)
            advanceUntilIdle()
            assertEquals(RecordingState.INTERRUPTED, bench.state.lastOutcome?.state)
            assertEquals(reason, bench.state.lastOutcome?.reason)
            assertTrue(bench.memory.packets.isEmpty())
        }
    }

    @Test
    fun turningTheTapOnWhileConnectedAllowsAStart() = runTest {
        val bench = Bench(this)
        val link = bench.connect()
        bench.enable()
        bench.start()
        bench.receive(text(IDENTITY), link)
        runCurrent()
        assertEquals(1, bench.memory.packets.size)
    }

    // ---- Policy

    @Test
    fun hardwareRecordingIsRefusedOutsideEngineeringConditions() = runTest {
        suspend fun refusal(
            bench: Bench,
            request: EngineeringRecordingRequest = HARDWARE_REQUEST,
        ) = assertIs<RecordingStartResult.Rejected>(bench.controller.start(request)).reason

        val release = Bench(this, debuggable = false).apply {
            enable()
            connect()
        }
        assertEquals(RecordingRejection.BUILD_NOT_ELIGIBLE, refusal(release))
        val simulatorOnly = Bench(this).apply {
            enable(EngineeringScope.SIMULATOR_ONLY)
            connect()
        }
        assertEquals(RecordingRejection.HARDWARE_NOT_APPROVED, refusal(simulatorOnly))
        val real = Bench(this).apply {
            enable()
            connect()
            controller.updateOwner(RecordingOwner("real", isDemo = false))
        }
        assertEquals(false, real.controller.enableEngineering(EngineeringScope.NON_PARTICIPANT_HARDWARE))
        assertEquals(RecordingRejection.NOT_ENABLED, refusal(real))
        val background = Bench(this).apply {
            enable()
            connect()
            controller.setForeground(false)
        }
        assertEquals(RecordingRejection.NOT_FOREGROUND, refusal(background))
        val wifi = Bench(this).apply {
            enable()
            hub.connectWifi()
        }
        assertEquals(RecordingRejection.UNSUPPORTED_SOURCE, refusal(wifi, EngineeringRecordingRequest(Source.WIFI)))
    }

    // ---- Tap failures

    @Test
    fun aFailureWhileRecordingIsCountedAndTheRecordingNeverSucceeds() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        bench.start()
        bench.failClock = true
        bench.hub.ble.receive(text(IDENTITY), NAME, bench.links, link)
        bench.failClock = false
        advanceUntilIdle()

        assertEquals(1, bench.hub.tapDiagnostics.value.notificationFailures)
        assertEquals("IllegalStateException", bench.hub.tapDiagnostics.value.lastFailure)
        assertEquals(RecordingState.INTERRUPTED, bench.state.lastOutcome?.state)
        assertEquals(EventReason.INTERNAL_ERROR, bench.state.lastOutcome?.reason)
        // Lost before the recorder: flagged on the outcome, in no notification counter.
        assertEquals(1, bench.state.lastOutcome?.inputFailures)
        assertEquals(0, bench.state.lastOutcome?.stats?.received)
        assertEquals(1, bench.hub.drain().size)
    }

    @Test
    fun fatalErrorsAreNotSwallowed() = runTest {
        val bench = Bench(this)
        val link = bench.connect()
        bench.hub.setRawTap(RawSensorTap { RawSensorConnection { throw OutOfMemoryError("test") } })
        val thrown = runCatching { bench.receive(text(IDENTITY), link) }.exceptionOrNull()
        assertIs<OutOfMemoryError>(thrown)
    }

    // ---- Acceptance scenarios

    private class Recorded(
        val outcome: RecordingOutcome,
        val directory: java.io.File,
        val events: List<String>,
    ) {
        val quality = checkNotNull(outcome.quality)
    }

    /** One hardware recording of [sent] into real files, which must verify and hold every payload. */
    private suspend fun TestScope.record(sent: List<ByteArray>): Recorded {
        val sink = FileRecordingSink(folder.newFolder())
        val bench = Bench(this, newSink = { sink })
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        sent.forEach {
            bench.receive(it.copyOf(), link)
            runCurrent()
        }
        val outcome = assertNotNull(bench.controller.stop(handle))
        val directory = assertNotNull(sink.directory)
        assertEquals(RecordingState.COMPLETED, outcome.state)
        val report = RecordingVerifier.verify(directory)
        assertTrue(report.isValid, report.problems.toString())
        val stored = directory.decodedPayloads()
        assertEquals(sent.size, stored.size)
        sent.zip(stored).forEach { (a, b) -> assertContentEquals(a, b) }
        return Recorded(outcome, directory, directory.csv(RecordingFiles.EVENTS).map { it.getValue("event_type") })
    }

    @Test
    fun sixNotificationsGiveTheDefinedPercentagesAndKeepTheMissingForearm() = runTest {
        val upperOnly = "0.259,0.000,0.000,0.966,0.000,0.000,0.000,0.000"
        val sent = listOf(IDENTITY, IDENTITY, upperOnly, "1,2,3", IDENTITY, IDENTITY).map(::text)
        val run = record(sent)

        val q = run.quality
        assertEquals(6, q.receivedNotifications)
        assertEquals(5, q.decodedFrames)
        assertEquals(5, q.upperReadings)
        assertEquals(4, q.forearmReadings)
        assertEquals(4, q.bothSensorFrames)
        assertEquals(1, run.outcome.stats?.malformed)
        assertEquals(100.0, assertNotNull(q.upperArmAvailabilityPercent), 1e-9)
        assertEquals(80.0, assertNotNull(q.forearmAvailabilityPercent), 1e-9)
        assertEquals(80.0, assertNotNull(q.pairedCoveragePercent), 1e-9)
        assertEquals(66.6667, assertNotNull(q.endToEndPairedYieldPercent), 1e-4)
        assertEquals(83.3333, assertNotNull(q.decodeSuccessPercent), 1e-4)
        assertEquals(16.6667, assertNotNull(q.invalidNotificationPercent), 1e-4)

        val packets = run.directory.csv(RecordingFiles.PACKETS)
        val samples = run.directory.csv(RecordingFiles.SAMPLES)
        assertEquals(6, packets.size)
        assertEquals(listOf("0", "1", "2", "4", "5"), samples.map { it.getValue("packet_id") })
        assertEquals("INVALID", packets[3].getValue("parse_status"))

        val partial = samples[2]
        for (axis in listOf("x", "y", "z", "w")) {
            assertEquals("0.0", partial.getValue("forearm_wire_$axis"))
            assertEquals("", partial.getValue("forearm_norm_$axis"))
        }
        assertEquals("false", partial.getValue("forearm_orientation_available"))
        assertEquals("true", partial.getValue("upper_orientation_available"))
        assertEquals("0.259", partial.getValue("upper_wire_x"))
        assertEquals("0.966", partial.getValue("upper_wire_w"))
        val upper = assertNotNull(assertIs<FrameResult.Ok>(FrameParser.parse(upperOnly)).frame.upper)
        assertEquals(upper.x, partial.getValue("upper_norm_x").toDouble())
        assertEquals(upper.w, partial.getValue("upper_norm_w").toDouble())
    }

    @Test
    fun aForearmThatIsAlwaysMissingLeavesTheUpperArmAndIsNoDisconnection() = runTest {
        val run = record(List(750) { text(UPPER_ARM_ONLY) })

        val q = run.quality
        assertEquals(750, q.receivedNotifications)
        assertEquals(750, q.decodedFrames)
        assertEquals(750, q.upperReadings)
        assertEquals(0, q.forearmReadings)
        assertEquals(0, q.bothSensorFrames)
        assertEquals(100.0, q.upperArmAvailabilityPercent)
        assertEquals(0.0, q.forearmAvailabilityPercent)
        assertEquals(0.0, q.pairedCoveragePercent)
        assertEquals(0.0, q.endToEndPairedYieldPercent)
        assertEquals(0, q.disconnections + q.bufferDrops)
        assertEquals(listOf("RECORDING_STARTED", "RECORDING_STOPPED"), run.events)
        val samples = run.directory.csv(RecordingFiles.SAMPLES)
        assertEquals(750, samples.count { it.getValue("upper_norm_w") == "1.0" && it.getValue("forearm_norm_w") == "" })
    }

    @Test
    fun onlyMalformedNotificationsHaveNoAvailabilityToReport() = runTest {
        val run = record(List(100) { text("bad,$it") })

        val q = run.quality
        assertEquals(100, q.receivedNotifications)
        assertEquals(100, run.outcome.stats?.malformed)
        assertEquals(0, q.decodedFrames)
        assertEquals(0, q.bothSensorFrames)
        assertNull(q.upperArmAvailabilityPercent)
        assertNull(q.forearmAvailabilityPercent)
        assertNull(q.pairedCoveragePercent)
        assertEquals(0.0, q.endToEndPairedYieldPercent)
        assertEquals(0.0, q.decodeSuccessPercent)
        assertEquals(100.0, q.invalidNotificationPercent)
        assertTrue(run.directory.csv(RecordingFiles.SAMPLES).isEmpty())
    }

    @Test
    fun anEmptyRecordingHasNoPercentages() = runTest {
        val q = record(emptyList()).quality

        assertEquals(0, q.receivedNotifications)
        val percentages =
            listOf(
                q.upperArmAvailabilityPercent,
                q.forearmAvailabilityPercent,
                q.pairedCoveragePercent,
                q.endToEndPairedYieldPercent,
                q.decodeSuccessPercent,
                q.invalidNotificationPercent,
            )
        assertTrue(percentages.all { it == null }, percentages.toString())
    }

    // ---- Source switching, into real files

    private fun TestScope.startIn(
        source: Source,
        sink: FileRecordingSink,
    ): Pair<Bench, Long> {
        val bench = Bench(this, newSink = { sink })
        bench.enable(if (source == Source.SIMULATOR) EngineeringScope.SIMULATOR_ONLY else EngineeringScope.NON_PARTICIPANT_HARDWARE)
        var link = 0L
        if (source == Source.SIMULATOR) bench.hub.startSimulator() else link = bench.connect()
        return bench to link
    }

    private fun Bench.simulate() = hub.pushSimulated(Quat(1.0, 0.0, 0.0, 0.0), null)

    private fun assertOneSourceChange(
        directory: java.io.File,
        next: Source,
    ) {
        val events = directory.csv(RecordingFiles.EVENTS)
        assertEquals(listOf("RECORDING_STARTED", "SOURCE_CHANGED", "RECORDING_INTERRUPTED"), events.map { it.getValue("event_type") })
        assertEquals(next.name, events[1].getValue("new_source"))
        assertEquals("SENSOR_LOST", events[2].getValue("reason"))
        val times = events.map { it.getValue("time_ns").toLong() }
        assertEquals(times.sorted(), times)
    }

    @Test
    fun switchingFromBluetoothToTheSimulatorIsNotedOnceAndMixesNothing() = runTest {
        val sink = FileRecordingSink(folder.newFolder())
        val (bench, link) = startIn(Source.BLUETOOTH, sink)
        bench.controller.start(HARDWARE_REQUEST)
        bench.receive(text(IDENTITY), link)
        bench.hub.startSimulator()
        bench.simulate()
        bench.receive(text(UPPER_ARM_ONLY), link)
        advanceUntilIdle()

        assertDisconnected(bench)
        assertEquals(ControllerPhase.IDLE, bench.state.phase)
        val directory = assertNotNull(sink.directory)
        assertOneSourceChange(directory, Source.SIMULATOR)
        assertEquals(listOf(IDENTITY), directory.decodedPayloads().map { String(it) })
        assertTrue("\"BLUETOOTH\"" in java.io.File(directory, RecordingFiles.MANIFEST).readText())
    }

    @Test
    fun switchingFromTheSimulatorToBluetoothIsNotedOnceAndMixesNothing() = runTest {
        val sink = FileRecordingSink(folder.newFolder())
        val (bench, _) = startIn(Source.SIMULATOR, sink)
        bench.controller.start(EngineeringRecordingRequest(Source.SIMULATOR))
        bench.simulate()
        val link = bench.connect()
        bench.receive(text(IDENTITY), link)
        advanceUntilIdle()

        assertDisconnected(bench)
        assertNull(bench.state.recordingId)
        val directory = assertNotNull(sink.directory)
        assertOneSourceChange(directory, Source.BLUETOOTH)
        assertEquals(1, directory.decodedPayloads().size)
        // The tracker goes on with the new source.
        assertEquals(1, bench.hub.drain().size)
    }

    @Test
    fun aSwitchWhileStartingCancelsTheStartWithoutASourceChange() = runTest {
        val bench = Bench(this)
        bench.enable()
        bench.connect()
        bench.openGate = CompletableDeferred()
        val start = async { bench.controller.start(HARDWARE_REQUEST) }
        runCurrent()
        bench.hub.startSimulator()
        bench.openGate?.complete(Unit)
        advanceUntilIdle()
        assertEquals(RecordingStartResult.Rejected(RecordingRejection.START_INVALIDATED), start.getCompleted())
        assertTrue(bench.memory.events.none { it.type == RecordingEventType.SOURCE_CHANGED })
        assertTrue(bench.memory.packets.isEmpty())
    }

    @Test
    fun aSwitchWhileFinalizingLeavesTheCompletedRecordingAlone() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        bench.receive(text(IDENTITY), link)
        val stop = async(start = CoroutineStart.UNDISPATCHED) { bench.controller.stop(handle) }
        assertEquals(ControllerPhase.FINALIZING, bench.state.phase)
        bench.hub.startSimulator()
        bench.simulate()
        advanceUntilIdle()
        assertEquals(RecordingState.COMPLETED, stop.getCompleted()?.state)
        assertEquals(1, bench.memory.packets.size)
        assertTrue(bench.memory.events.none { it.type == RecordingEventType.SOURCE_CHANGED })
    }

    @Test
    fun silenceIsNeitherADisconnectionNorASourceSwitch() = runTest {
        val bench = Bench(this)
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        bench.receive(text(IDENTITY), link)
        bench.clock.advanceMillis(60_000)
        bench.receive(text(IDENTITY), link)
        val outcome = assertNotNull(bench.controller.stop(handle))
        assertEquals(RecordingState.COMPLETED, outcome.state)
        assertEquals(listOf(RecordingEventType.RECORDING_STARTED, RecordingEventType.RECORDING_STOPPED), bench.memory.events.map { it.type })
    }

    // ---- Real files

    @Test
    fun sevenHundredAndFiftySyntheticNotificationsBecomeVerifiedFiles() = runTest {
        val sink = FileRecordingSink(folder.root)
        val bench = Bench(this, newSink = { sink })
        bench.enable()
        val link = bench.connect()
        val handle = bench.start()
        val sent = List(750) { text(if (it % 5 == 4) UPPER_ARM_ONLY else IDENTITY) }
        sent.forEach {
            bench.receive(it.copyOf(), link)
            runCurrent()
        }
        val outcome = assertNotNull(bench.controller.stop(handle))
        val directory = assertNotNull(sink.directory)

        assertEquals(RecordingState.COMPLETED, outcome.state)
        val quality = assertNotNull(outcome.quality)
        assertEquals(750, quality.receivedNotifications)
        assertEquals(750, quality.upperReadings)
        assertEquals(600, quality.forearmReadings)
        assertEquals(600, quality.bothSensorFrames)
        assertEquals(0, quality.bufferDrops + quality.invalidPackets + quality.fileWriteErrors)
        assertEquals(750, quality.decodedFrames)
        assertEquals(80.0, quality.forearmAvailabilityPercent)
        assertEquals(80.0, quality.pairedCoveragePercent)
        assertEquals(80.0, quality.endToEndPairedYieldPercent)
        val report = RecordingVerifier.verify(directory)
        assertTrue(report.isValid, report.problems.toString())
        assertEquals((RecordingFiles.CHECKSUMMED + RecordingFiles.CHECKSUMS).toSet(), directory.list()!!.toSet())
        val stored = directory.decodedPayloads()
        assertEquals(750, stored.size)
        sent.zip(stored).forEach { (a, b) -> assertContentEquals(a, b) }
        val manifest = java.io.File(directory, RecordingFiles.MANIFEST).readText()
        for (expected in listOf("\"ENGINEERING_TEST\"", "\"BLUETOOTH\"", "\"ENGINEERING\"")) assertTrue(expected in manifest, expected)
    }
}

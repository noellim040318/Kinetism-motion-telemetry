package com.kinetism.app.recording

import android.os.Looper
import com.kinetism.app.KinetismApplication
import com.kinetism.app.ui.session.LiveArm
import com.kinetism.app.ui.session.SensorPort
import com.kinetism.app.ui.session.practiceOnly
import com.kinetism.data.backend.AuthState
import com.kinetism.data.demo.DemoRole
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.Source
import com.kinetism.domain.sensor.TimedFrame
import com.kinetism.sensor.RawSensorConnection
import com.kinetism.sensor.RawSensorTap
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.EngineeringScope
import com.kinetism.sensor.recording.EventReason
import com.kinetism.sensor.recording.RecordingController
import com.kinetism.sensor.recording.RecordingControllerState
import com.kinetism.sensor.recording.RecordingRejection
import com.kinetism.sensor.recording.RecordingState
import com.kinetism.sensor.recording.RecordingVerifier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The app's own simulator, through the real hub, recorder and file sink. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SimulatorRecordingTest {
    private val app get() = RuntimeEnvironment.getApplication() as KinetismApplication
    private val container get() = app.container
    private val hub get() = container.sensorHub
    private val engineering get() = container.engineeringRecording
    private val recordings get() = File(app.noBackupFilesDir, "recordings")

    private var nanos = 0L

    /** The live arm on the real hub, with a clock the test moves. */
    private val arm by lazy {
        val port =
            object : SensorPort {
                override fun source(): Source = hub.link.source()

                override fun stats(): LinkStats = hub.link.stats()

                override fun drain(): List<TimedFrame> = hub.drain()

                override fun pushSimulated(
                    upper: Quat,
                    forearm: Quat?,
                ) = hub.pushSimulated(upper, forearm)

                override fun connect(
                    source: Source,
                    udpPort: Int,
                ) = error("not used")
            }
        LiveArm(port, "test", Side.RIGHT, clock = { nanos })
    }

    @After
    fun disconnect() {
        hub.disconnect()
    }

    private fun startDemo() {
        container.startDemo(DemoRole.PATIENT)
        engineering.setForeground(true)
    }

    private fun startRecorder(): RecordingController {
        startDemo()
        hub.startSimulator()
        assertTrue(engineering.enable())
        return assertNotNull(engineering.controller.value)
    }

    private fun RecordingController.await(done: (RecordingControllerState) -> Boolean): RecordingControllerState = runBlocking { withTimeout(10_000) { state.first(done) } }

    private fun RecordingController.record(movement: Movement? = null) {
        engineering.start(movement)
        await { it.phase == ControllerPhase.ACTIVE }
    }

    private fun RecordingController.finished(): RecordingControllerState = await { it.phase == ControllerPhase.IDLE && it.lastOutcome != null }

    private fun RecordingController.stopRecording(): RecordingControllerState = runBlocking {
        withTimeout(10_000) {
            while (state.value.phase == ControllerPhase.ACTIVE) {
                engineering.stop()
                Thread.sleep(10)
            }
        }
        finished()
    }

    /** Moves the virtual elbow while the live arm streams it; returns the frames it was asked to send. */
    private fun move(ticks: Int): List<String> = buildList {
        repeat(ticks) { i ->
            arm.simSetAngles(elbowDeg = (i * 5 % 130).toDouble())
            val before = hub.link.stats().packets
            nanos += 40_000_000
            arm.tick()
            val (upper, forearm) = arm.simArm.quats()
            repeat((hub.link.stats().packets - before).toInt()) { add(FrameParser.encode(upper, forearm)) }
        }
    }

    private fun directory(id: Any?): File = assertNotNull(recordings.listFiles()).map { File(it, id.toString()) }.single { it.isDirectory }

    private fun payloads(directory: File): List<String> = File(directory, "ble_packets.csv")
        .readLines()
        .drop(1)
        .map { String(Base64.getDecoder().decode(it.split(',')[3]), Charsets.UTF_8) }

    @Test
    fun nothingRecordsOrExistsUntilEnabledAndStarted() {
        startDemo()
        assertNull(engineering.controller.value)
        hub.startSimulator()
        move(10)
        assertNull(engineering.controller.value)
        assertFalse(recordings.exists())

        assertTrue(engineering.enable())
        val recorder = assertNotNull(engineering.controller.value)
        // Selecting the simulator again, with engineering on, still starts nothing.
        hub.startSimulator()
        move(10)
        assertEquals(ControllerPhase.IDLE, recorder.state.value.phase)
        assertFalse(recordings.exists())
    }

    @Test
    fun aReleaseBuildOrNoDemoAccountCannotEnable() {
        var created = 0
        for ((available, signedIn) in listOf(false to true, true to false)) {
            val switch =
                EngineeringRecording(
                    available = available,
                    scope = container.scope,
                    hub = { hub },
                    createController = {
                        created++
                        container.recording
                    },
                    demoAccount = { if (signedIn) com.kinetism.sensor.recording.RecordingOwner("demo", true) else null },
                    findFiles = { null },
                )
            assertFalse(switch.enable())
            assertNull(switch.controller.value)
        }
        assertEquals(0, created)
    }

    /** The app's own switch and account wiring: signed in to nothing but the demo can enable it. */
    @Test
    fun theAppsSwitchRefusesEverythingButADemoAccount() {
        engineering.setForeground(true)
        assertFalse(engineering.enable())
        assertFalse(engineering.enable(EngineeringScope.NON_PARTICIPANT_HARDWARE))
        assertNull(engineering.controller.value)
    }

    @Test
    fun theSimulatorsOwnFramesBecomeAVerifiedSyntheticRecording() {
        val recorder = startRecorder()
        recorder.record(Movement.ELBOW_FLEXION)
        val sent = move(60)
        val outcome = assertNotNull(recorder.stopRecording().lastOutcome)

        assertTrue(outcome.succeeded)
        assertEquals(0, outcome.producerViolations)
        assertEquals(sent.size.toLong(), outcome.stats?.received)
        assertTrue(sent.size in 55..65, "about one frame per 40 ms tick: ${sent.size}")

        val directory = directory(outcome.recordingId)
        assertEquals(sent, payloads(directory))
        assertTrue(sent.distinct().size > 10, "the arm moved")
        val report = RecordingVerifier.verify(directory)
        assertTrue(report.isValid, report.problems.toString())
        for (name in listOf("manifest.json", "ble_packets.csv", "samples.csv", "events.csv", "quality.json", "checksums.sha256")) {
            assertTrue(File(directory, name).isFile, name)
        }
        val manifest = File(directory, "manifest.json").readText()
        for (expected in listOf("\"SYNTHETIC\"", "\"SIMULATOR\"", "\"ENGINEERING\"", "\"MANUAL_RESEARCH\"", "\"ELBOW_FLEXION\"")) {
            assertTrue(expected in manifest, expected)
        }

        val account = assertNotNull(container.session.value?.authState?.value as? AuthState.SignedIn ?: demoAccount())
        val contents = directory.walk().filter { it.isFile }.joinToString("") { it.readText() } + directory.path
        for (identity in listOfNotNull(account.userId, account.email, account.profile?.fullName)) {
            assertFalse(identity in contents, "no identity in the files")
        }
        val check = runBlocking { withTimeout(10_000) { engineering.fileCheck.first { it != null } } }
        assertTrue(assertNotNull(check).verified)
        assertEquals(outcome.recordingId, check.recordingId)
    }

    private fun demoAccount(): AuthState.SignedIn? = runBlocking { withTimeout(10_000) { container.authState.first { it is AuthState.SignedIn } } } as? AuthState.SignedIn

    @Test
    fun theTrackerGetsTheSameFramesWithAndWithoutRecordingAndAfterStop() {
        startDemo()
        hub.startSimulator()

        fun tracked(): List<Any> {
            hub.drain()
            repeat(20) { hub.pushSimulated(arm.simArm.quats().first, arm.simArm.quats().second) }
            return hub.drain().map { it.frame }
        }
        val without = tracked()
        engineering.enable()
        val recorder = assertNotNull(engineering.controller.value)
        recorder.record()
        assertEquals(without, tracked())
        recorder.stopRecording()
        assertEquals(without, tracked())
        assertEquals(Source.SIMULATOR, hub.link.source())
    }

    @Test
    fun aFailingTapLeavesTheSimulatorWorking() {
        startDemo()
        hub.startSimulator()
        val before = hub.tapDiagnostics.value
        hub.setRawTap(RawSensorTap { _: Source -> RawSensorConnection { error("tap failed") } })
        assertEquals(3, move(3).size)
        assertEquals(before.notificationFailures + 3, hub.tapDiagnostics.value.notificationFailures)
        hub.setRawTap(RawSensorTap { _: Source -> error("tap failed") })
        assertEquals(3, move(3).size)
        assertEquals(before.connectFailures + 1, hub.tapDiagnostics.value.connectFailures)
        hub.setRawTap(null)
    }

    private fun interruptedBy(
        expected: EventReason,
        act: () -> Unit,
    ) {
        val recorder = startRecorder()
        recorder.record()
        move(5)
        act()
        val outcome = assertNotNull(recorder.finished().lastOutcome)
        assertEquals(RecordingState.INTERRUPTED, outcome.state)
        assertEquals(expected, outcome.reason)
        // The files are kept and stay marked incomplete.
        val directory = directory(outcome.recordingId)
        assertFalse(RecordingVerifier.verify(directory).isValid)
        assertTrue(File(directory, ".incomplete").exists())
    }

    @Test
    fun switchingSourceInterrupts() = interruptedBy(EventReason.SENSOR_LOST) { hub.disconnect() }

    @Test
    fun restartingTheSimulatorInterrupts() = interruptedBy(EventReason.SENSOR_LOST) { hub.startSimulator() }

    @Test
    fun demoExitInterruptsAndSwitchesOff() {
        interruptedBy(EventReason.ACCOUNT_CHANGED) { container.exitDemo() }
        assertNull(engineering.controller.value)
    }

    @Test
    fun disablingInterruptsAndTheSimulatorGoesOn() {
        interruptedBy(EventReason.USER_REQUEST) { engineering.disable() }
        assertEquals(3, move(3).size)
    }

    @Test
    fun backgroundingInterrupts() = interruptedBy(EventReason.APP_BACKGROUNDED) { engineering.setForeground(false) }

    @Test
    fun repeatedRecordingsAreIndependentAndADoubleStartMakesOne() {
        val recorder = startRecorder()
        recorder.record()
        engineering.start(null)
        val first = move(10)
        val one = assertNotNull(recorder.stopRecording().lastOutcome)
        recorder.record()
        val second = move(7)
        engineering.stop()
        val two = assertNotNull(recorder.await { it.phase == ControllerPhase.IDLE && it.lastOutcome?.recordingId != one.recordingId }.lastOutcome)

        assertTrue(one.succeeded && two.succeeded)
        assertEquals(first, payloads(directory(one.recordingId)))
        assertEquals(second, payloads(directory(two.recordingId)))
        assertEquals(2, assertNotNull(recordings.listFiles()).sumOf { it.listFiles().orEmpty().size })
    }

    @Test
    fun hardwareModeNeedsAGattLinkAndRecordsNothingByItself() {
        startDemo()
        assertTrue(engineering.enable(EngineeringScope.NON_PARTICIPANT_HARDWARE))
        val recorder = assertNotNull(engineering.controller.value)
        engineering.start(null, Source.BLUETOOTH)
        assertEquals(RecordingRejection.SOURCE_MISMATCH, recorder.await { it.lastRejection != null }.lastRejection)
        hub.startSimulator()
        engineering.start(null)
        assertEquals(RecordingRejection.MODE_MISMATCH, recorder.await { it.lastRejection == RecordingRejection.MODE_MISMATCH }.lastRejection)
        assertFalse(recordings.exists())
    }

    @Test
    fun simulatorPracticeIsStillNeverSavedOutsideTheDemo() {
        assertTrue(practiceOnly(true, false))
        assertFalse(practiceOnly(true, true))
    }

    @Test
    fun aDoubleTapStartsOneRecordingAndAModeChangeEndsIt() {
        val recorder = startRecorder()
        engineering.start(null)
        engineering.start(null)
        recorder.await { it.phase == ControllerPhase.ACTIVE }
        assertNull(recorder.state.value.lastRejection)

        assertTrue(engineering.enable(EngineeringScope.NON_PARTICIPANT_HARDWARE))
        val outcome = assertNotNull(recorder.finished().lastOutcome)
        assertEquals(EventReason.USER_REQUEST, outcome.reason)
        assertFalse(outcome.succeeded)
        // The simulator cannot be recorded as a bench test.
        engineering.start(null)
        assertEquals(RecordingRejection.MODE_MISMATCH, recorder.await { it.lastRejection != null }.lastRejection)
    }

    @Test
    fun aNewAccountSeesNothingOfTheLastOnesRecordings() {
        val recorder = startRecorder()
        recorder.record()
        recorder.stopRecording()
        container.exitDemo()
        assertNull(engineering.controller.value)
        assertNull(engineering.fileCheck.value)

        startDemo()
        // The new demo's account arrives through the main looper.
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(engineering.enable())
        val next = assertNotNull(engineering.controller.value)
        assertTrue(next.state.value.lastOutcomeWithdrawn, "the last account's result is not shown")
        assertNull(engineering.fileCheck.value)
        hub.startSimulator()
        next.record()
        next.stopRecording()
        assertFalse(next.state.value.lastOutcomeWithdrawn)
    }
}

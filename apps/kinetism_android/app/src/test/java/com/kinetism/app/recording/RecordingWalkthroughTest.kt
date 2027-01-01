package com.kinetism.app.recording

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import com.kinetism.app.KinetismApplication
import com.kinetism.app.MainActivity
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.RawSensorConnection
import com.kinetism.sensor.RawSensorTap
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.DataOrigin
import com.kinetism.sensor.recording.EventReason
import com.kinetism.sensor.recording.RecordingController
import com.kinetism.sensor.recording.RecordingRejection
import com.kinetism.sensor.recording.VerificationProblemKind
import com.kinetism.sensor.recording.rawTap
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Me, the engineering switch, the sensor screen, a recording of the simulator, and its result. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
open class RecordingWalkthroughTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    protected open val suffix = ""

    private val container get() = (RuntimeEnvironment.getApplication() as KinetismApplication).container

    @After
    fun disconnect() = container.sensorHub.disconnect()

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** Also moves the recorder's clock: Robolectric holds it still, and counters publish by it. */
    private fun step() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
        compose.mainClock.advanceTimeBy(500)
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(15_000) {
        step()
        condition()
    }

    /** Clicks through semantics: the sensor screen's frame loop rules out the automatic scroll. */
    private fun click(text: String) {
        waitFor { shown(text) }
        compose.onAllNodesWithText(text).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        step()
    }

    private fun tab(label: String) {
        compose.onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    private fun scrollTo(
        text: String,
        top: Float = 500f,
    ) {
        val y = compose.onAllNodesWithText(text).onFirst().fetchSemanticsNode().positionInRoot.y
        compose.onAllNodes(hasScrollAction()).onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, y - top) }
        step()
    }

    private fun shot(name: String) {
        val dir = File("build/screenshots").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "$name$suffix.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun choose(mode: String) {
        compose.onAllNodesWithText(mode).onFirst().performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun openMe() {
        compose.waitUntil(15_000) { shown("Try the demo") }
        compose.onAllNodesWithText("As a patient and caregiver").onFirst().performScrollTo().performClick()
        compose.waitUntil(15_000) { shown("Today's exercise flow") }
        tab("Me")
        compose.waitUntil(15_000) { shown("Engineering recording") }
    }

    /**
     * SYNTHETIC Bluetooth: the hub's link and the recorder are told of a connection and fed
     * frames directly. No radio, GATT or sensor takes part, so this verifies no hardware.
     */
    @Test
    fun aDebugDemoRecordsABenchTest() {
        openMe()
        assertNull(container.engineeringRecording.controller.value, "off by default")
        choose("Physical hardware bench test")
        assertNull(container.engineeringRecording.controller.value, "not before it is confirmed")
        shot("bench-confirm")
        click("Enable bench test")
        val recorder = checkNotNull(container.engineeringRecording.controller.value)
        assertEquals(ControllerPhase.IDLE, recorder.state.value.phase, "switching it on records nothing")
        assertFalse(recordings.exists())
        compose.onAllNodesWithText("Connect sensor").onFirst().performScrollTo()
        compose.mainClock.autoAdvance = false
        click("Connect sensor")
        waitFor { shown("PHYSICAL BENCH TEST") }
        compose.onNodeWithText("Start recording").assertIsNotEnabled()

        val link = container.sensorHub.link
        link.reset(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        container.sensorHub.publish()
        val token = recorder.sourceConnected(Source.BLUETOOTH)

        fun notify(forearm: Quat?) {
            val line = FrameParser.encode(Quat.IDENTITY, forearm)
            val frame = (FrameParser.parse(line) as FrameResult.Ok).frame
            link.noteNotification(Source.BLUETOOTH, paired = frame.isPaired)
            link.push(Source.BLUETOOTH, frame)
            recorder.onRaw(token, line.toByteArray())
        }

        waitFor { text("Last notification") == "None yet" }
        notify(null)
        waitFor {
            notify(null)
            shown("Not reporting")
        }
        assertEquals("None yet", text("Last paired frame"), "upper-arm frames are not paired")
        assertEquals(ControllerPhase.IDLE, recorder.state.value.phase, "a connection records nothing")
        scrollTo("Recording", top = 300f)
        shot("bench-upper-only")
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        notify(null)
        notify(Quat.IDENTITY)
        waitFor { !shown("Not reporting") }
        notify(null)

        // Silence: the sensors read as stale while the recording's time goes on.
        waitFor { shown("No recent data") }
        waitFor { text("Last notification").startsWith("Silent for") && text("Last paired frame").startsWith("Silent for") }
        val before = text("Duration")
        repeat(4) { step() }
        assertNotEquals(before, text("Duration"))
        click("Show diagnostics")
        waitFor { shown("Paired coverage") }
        // In the silence, everything received has also been counted as decoded.
        waitFor { text("Decoded frames") == text("Notifications received") }
        assertEquals("100.0 %", text("Decoding success"))
        scrollTo("Status", top = 200f)
        shot("bench-recording-diagnostics")
        click("Stop recording")
        waitFor { shown("Files saved on this phone and verified.") }
        // The sensors are shown with no recording running, too.
        waitFor { shown("No recent data") }
        val first = checkNotNull(recorder.state.value.lastOutcome)
        assertEquals(DataOrigin.ENGINEERING_TEST, first.origin)
        assertEquals(Source.BLUETOOTH, first.source)
        assertNull(first.movement)
        val manifest = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "recordings")
            .walk()
            .first { it.name.startsWith("manifest") && it.parentFile?.name == first.recordingId.toString() }
            .readText()
        assertTrue("ENGINEERING_TEST" in manifest && "BLUETOOTH" in manifest)
        assertTrue("SYNTHETIC" !in manifest)
        scrollTo("Last recording", top = 200f)
        shot("bench-saved")

        // A second recording, cut off by the link dropping, then a reconnection.
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        notify(Quat.IDENTITY)
        link.setState(Source.BLUETOOTH, LinkState.Reconnecting("lost"))
        recorder.sourceLost(token)
        waitFor { shown("This recording is not complete: interrupted.") }
        val second = checkNotNull(recorder.state.value.lastOutcome)
        assertNotEquals(first.recordingId, second.recordingId)
        assertEquals(EventReason.SENSOR_LOST, second.reason)
        assertEquals(1L, second.stats?.received)
        link.setState(Source.BLUETOOTH, LinkState.Streaming("Physio_A"))
        recorder.sourceConnected(Source.BLUETOOTH)
        repeat(4) { step() }
        assertEquals(ControllerPhase.IDLE, recorder.state.value.phase, "a reconnection resumes nothing")
        assertEquals(second.recordingId, recorder.state.value.lastOutcome?.recordingId)
        waitFor { container.engineeringRecording.fileCheck.value?.recordingId == second.recordingId }
        step()
        // The interrupted recording keeps its incomplete marker, and so does not verify.
        assertEquals(listOf(VerificationProblemKind.INCOMPLETE), container.engineeringRecording.fileCheck.value?.problems)
        waitFor { shown("Files kept, not verified: INCOMPLETE") }
        scrollTo("Last recording", top = 200f)
        shot("bench-interrupted")

        // Data that could not be handed to the recorder ends it, and the summary says so.
        val third = recorder.sourceConnected(Source.BLUETOOTH)
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        recorder.reportInputFailure(third)
        waitFor { recorder.state.value.phase == ControllerPhase.IDLE && recorder.state.value.lastOutcome?.inputFailures == 1 }
        waitFor { shown("Input failures") && text("Input failures") == "1" }
        assertEquals("INTERNAL_ERROR", text("Reason"))
    }

    private val recordings get() = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "recordings")

    /** The simulator selected and running on the sensor screen, after one verified recording. */
    private fun afterOneSavedRecording(tap: (RecordingController) -> Unit = {}): RecordingController {
        openMe()
        choose("Synthetic simulator")
        val recorder = checkNotNull(container.engineeringRecording.controller.value)
        tap(recorder)
        compose.onAllNodesWithText("Connect sensor").onFirst().performScrollTo()
        compose.mainClock.autoAdvance = false
        click("Connect sensor")
        click("Start simulator")
        click("Start recording")
        waitFor {
            Thread.sleep(20)
            recorder.stats.value.received >= 3
        }
        click("Stop recording")
        waitFor { shown("Files saved on this phone and verified.") }
        return recorder
    }

    /** A real file in the way of the recordings directory: the files cannot be created. */
    @Test
    fun aRecordingThatCannotStartShowsNoEarlierSuccess() {
        val recorder = afterOneSavedRecording()
        assertTrue(recordings.deleteRecursively())
        assertTrue(recordings.createNewFile())
        click("Start recording")
        waitFor { shown("The recording files could not be created.") }
        assertEquals(RecordingRejection.SINK_OPEN_FAILED, recorder.state.value.lastRejection)
        assertEquals(ControllerPhase.IDLE, recorder.state.value.phase)
        assertFalse(shown("Files saved on this phone and verified."))
        assertFalse(shown("Last recording"))
    }

    /** A directory in the way of the packet file, so the next real write fails. */
    @Test
    fun aWriteFailureDuringARecordingIsShownAsFailed() {
        val recorder = afterOneSavedRecording()
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        val id = recorder.state.value.recordingId.toString()
        val packets = File(recordings.walk().first { it.name == id }, "ble_packets.csv")
        assertTrue(packets.delete() && packets.mkdir())
        waitFor {
            Thread.sleep(20)
            recorder.state.value.phase == ControllerPhase.IDLE
        }
        assertEquals(EventReason.OUTPUT_ERROR, recorder.state.value.lastOutcome?.reason)
        waitFor { shown("This recording is not complete: failed.") }
        assertEquals("OUTPUT_ERROR", text("Reason"))
        waitFor { container.engineeringRecording.fileCheck.value?.recordingId?.toString() == id }
        step()
        assertEquals(false, container.engineeringRecording.fileCheck.value?.verified)
        assertFalse(shown("Files saved on this phone and verified."))
    }

    /** The hub's own tap, throwing on a simulator notification while a recording runs. */
    @Test
    fun aThrowingTapDuringARecordingIsShownAndEndsIt() {
        var broken = false
        val recorder =
            afterOneSavedRecording { recorder ->
                val real = recorder.rawTap()
                container.sensorHub.setRawTap(
                    RawSensorTap { source ->
                        val connection = real.connected(source)
                        object : RawSensorConnection by connection {
                            override fun notification(bytes: ByteArray) {
                                if (broken) error("tap failed")
                                connection.notification(bytes)
                            }
                        }
                    },
                )
            }
        val before = container.sensorHub.tapDiagnostics.value.notificationFailures
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        broken = true
        waitFor { recorder.state.value.phase == ControllerPhase.IDLE }
        assertTrue(container.sensorHub.tapDiagnostics.value.notificationFailures > before)
        waitFor { shown("This recording is not complete: failed.") || shown("This recording is not complete: interrupted.") }
        waitFor { text("Input failures") != "0" }
        assertEquals("INTERNAL_ERROR", text("Reason"))
        waitFor { container.engineeringRecording.fileCheck.value?.recordingId == recorder.state.value.lastOutcome?.recordingId }
        step()
        assertFalse(shown("Files saved on this phone and verified."))
    }

    @Test
    fun theTherapistDemoHasNoEngineeringSwitch() {
        compose.waitUntil(15_000) { shown("Try the demo") }
        compose.onAllNodesWithText("As a physiotherapist").onFirst().performScrollTo().performClick()
        compose.waitUntil(15_000) { shown("Me") || shown("Settings") }
        if (shown("Me")) tab("Me")
        compose.waitForIdle()
        assertFalse(shown("Engineering recording"))
        assertNull(container.engineeringRecording.controller.value)
    }

    /** The value beside a [KeyValue] label: the next text on the same line. */
    private fun text(label: String): String {
        val key = compose.onAllNodesWithText(label).onFirst().fetchSemanticsNode()
        return compose
            .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
            .fetchSemanticsNodes()
            .first { it.id != key.id && abs(it.positionInRoot.y - key.positionInRoot.y) < 1f }
            .config[SemanticsProperties.Text]
            .joinToString { it.text }
    }

    @Test
    fun aDebugDemoRecordsTheSimulator() {
        openMe()
        choose("Synthetic simulator")
        shot("recording-switch")
        compose.onAllNodesWithText("Connect sensor").onFirst().performScrollTo()
        compose.mainClock.autoAdvance = false
        click("Connect sensor")
        waitFor { shown("SYNTHETIC DATA") }
        click("Start simulator")
        // The screen stays: it does not continue on its own while engineering recording is on.
        repeat(4) { step() }
        waitFor { shown("Start recording") }
        click("Elbow flexion")
        click("Start recording")
        val recorder = checkNotNull(container.engineeringRecording.controller.value)
        waitFor {
            Thread.sleep(20)
            recorder.stats.value.received >= 5
        }
        waitFor { shown("Stop recording") }
        scrollTo("Recording", top = 300f)
        shot("recording-live")
        click("Stop recording")
        waitFor { shown("Files saved on this phone and verified.") }
        scrollTo("Last recording", top = 300f)
        shot("recording-saved")

        // Nothing of the recording is queued for upload, and leaving the demo keeps its files.
        val id = checkNotNull(recorder.state.value.lastOutcome).recordingId
        val repository = checkNotNull(container.repository.value)
        assertEquals(emptyList(), runBlocking { repository.outboxItems.first() })

        // Leaving the screen on the activity level: a new recording is interrupted.
        click("Start recording")
        waitFor { recorder.state.value.phase == ControllerPhase.ACTIVE }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        waitFor { recorder.state.value.phase == ControllerPhase.IDLE }
        assertEquals(EventReason.APP_BACKGROUNDED, recorder.state.value.lastOutcome?.reason)

        container.exitDemo()
        assertTrue(recordings.walk().any { it.name == id.toString() })
    }
}

/** The same walkthrough on a dark phone (screenshots end in `-black`). */
@Config(sdk = [36], qualifiers = "w411dp-h891dp-night-xxhdpi")
class RecordingWalkthroughBlackTest : RecordingWalkthroughTest() {
    override val suffix = "-black"
}

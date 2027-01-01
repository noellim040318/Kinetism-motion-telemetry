package com.kinetism.app

import com.kinetism.data.demo.DemoRole
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.EngineeringRecordingRequest
import com.kinetism.sensor.recording.RecordingRejection
import com.kinetism.sensor.recording.RecordingStartResult
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The app owns one recorder, and nothing it does starts it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingWiringTest {
    private val app get() = RuntimeEnvironment.getApplication() as KinetismApplication

    @Test
    fun demoAndSensorConnectionRecordNothing() {
        val container = app.container
        container.startDemo(DemoRole.PATIENT)
        container.sensorHub.startSimulator()

        val recording = container.recording
        assertSame(recording, container.recording)
        assertEquals(ControllerPhase.IDLE, recording.state.value.phase)
        assertNull(recording.state.value.engineeringScope)
        assertNull(recording.state.value.lastOutcome)
        val result = runBlocking { recording.start(EngineeringRecordingRequest(container.sensorHub.link.source())) }
        // The release unit tests run with BuildConfig.DEBUG false.
        val expected = if (BuildConfig.DEBUG) RecordingRejection.NOT_ENABLED else RecordingRejection.BUILD_NOT_ELIGIBLE
        assertEquals(RecordingStartResult.Rejected(expected), result)
        assertFalse(File(app.noBackupFilesDir, "recordings").exists())
        container.sensorHub.disconnect()
    }
}

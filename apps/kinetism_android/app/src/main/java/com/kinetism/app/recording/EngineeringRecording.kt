package com.kinetism.app.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.SensorHub
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.EngineeringRecordingRequest
import com.kinetism.sensor.recording.EngineeringScope
import com.kinetism.sensor.recording.RecordingController
import com.kinetism.sensor.recording.RecordingHandle
import com.kinetism.sensor.recording.RecordingOwner
import com.kinetism.sensor.recording.RecordingStartResult
import com.kinetism.sensor.recording.RecordingVerifier
import com.kinetism.sensor.recording.VerificationProblemKind
import com.kinetism.sensor.recording.rawTap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** What [RecordingVerifier] found for a finished recording. */
data class FileCheck(
    val recordingId: UUID,
    val found: Boolean,
    val verified: Boolean,
    val problems: List<VerificationProblemKind> = emptyList(),
)

/**
 * Connects the sensor hub to the recorder while an engineer has switched engineering recording
 * on: debug builds and the demo account only. Off at every app start, and until then neither
 * the recorder nor the raw tap exists. Recordings start only from [start].
 *
 * Main thread only, like the sensor hub it taps.
 */
class EngineeringRecording(
    /** False in a release build: nothing here can then be switched on. */
    val available: Boolean,
    private val scope: CoroutineScope,
    private val hub: () -> SensorHub,
    private val createController: () -> RecordingController,
    /** The signed-in demo account, or null for a real account or nobody. */
    private val demoAccount: () -> RecordingOwner?,
    private val findFiles: (UUID) -> File?,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private var recorder: RecordingController? = null
    private var foreground = false

    @Volatile private var handle: RecordingHandle? = null

    private val active = MutableStateFlow<RecordingController?>(null)

    /** The recorder while engineering recording is on, otherwise null. */
    val controller: StateFlow<RecordingController?> = active.asStateFlow()

    private val check = MutableStateFlow<FileCheck?>(null)
    val fileCheck: StateFlow<FileCheck?> = check.asStateFlow()

    private var enabledScope: EngineeringScope? = null

    /** The app's own switch allows the simulator only; hardware needs the engineer to say so. */
    fun enable(engineeringScope: EngineeringScope = EngineeringScope.SIMULATOR_ONLY): Boolean {
        // Already on: only the scope changes, which ends a running recording. The tap stays.
        active.value?.let { running ->
            if (!running.enableEngineering(engineeringScope)) return false
            enabledScope = engineeringScope
            return true
        }
        if (!available) return false
        val owner = demoAccount() ?: return false
        val controller = recorder ?: createController().also {
            recorder = it
            verifyFinished(it)
        }
        controller.updateOwner(owner)
        controller.setForeground(foreground)
        // The hub reports the current source to a new tap, then every later connection.
        hub().setRawTap(controller.rawTap())
        if (!controller.enableEngineering(engineeringScope)) {
            hub().setRawTap(null)
            return false
        }
        enabledScope = engineeringScope
        active.value = controller
        return true
    }

    fun disable() {
        val controller = active.value ?: return
        controller.disableEngineering()
        hub().setRawTap(null)
        active.value = null
    }

    /** Call at every sign-out, demo exit and demo start, before the new account acts. */
    fun accountChanged() {
        recorder?.updateOwner(null)
        disable()
        handle = null
        check.value = null
    }

    fun setForeground(isForeground: Boolean) {
        foreground = isForeground
        recorder?.setForeground(isForeground)
    }

    /** Starts a recording of [source], the simulator unless said otherwise. Refusals show in the controller's state. */
    fun start(
        movement: Movement?,
        source: Source = Source.SIMULATOR,
    ) {
        val controller = active.value ?: return
        // A second tap while one starts or runs is not a new request.
        if (controller.state.value.phase != ControllerPhase.IDLE) return
        // The app scope: leaving the screen must not cancel the recording. Undispatched, so the
        // start is registered before a second tap can look.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = controller.start(EngineeringRecordingRequest(source, movement = movement))
            if (result is RecordingStartResult.Started) {
                handle = result.handle
                // The panel's "time since" rows describe this recording, not what came before it.
                hub().link.clearNotificationAges()
            }
        }
    }

    fun stop() {
        val controller = active.value ?: return
        val current = handle ?: return
        scope.launch { controller.stop(current) }
    }

    private fun verifyFinished(controller: RecordingController) {
        scope.launch {
            controller.state
                .mapNotNull { it.lastOutcome?.recordingId }
                .distinctUntilChanged()
                .collect { id -> check.value = withContext(io) { verify(id) } }
        }
    }

    private fun verify(id: UUID): FileCheck = try {
        val directory = findFiles(id)
        if (directory == null) {
            FileCheck(id, found = false, verified = false)
        } else {
            val report = RecordingVerifier.verify(directory)
            FileCheck(id, found = true, verified = report.isValid, problems = report.problems.map { it.kind }.distinct())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        FileCheck(id, found = false, verified = false)
    }
}

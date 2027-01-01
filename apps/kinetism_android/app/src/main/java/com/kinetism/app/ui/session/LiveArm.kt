package com.kinetism.app.ui.session

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import com.kinetism.app.AppContainer
import com.kinetism.app.demo.PoseSample
import com.kinetism.app.ui.PatientDeps
import com.kinetism.data.model.PatientRow
import com.kinetism.domain.clinical.Anthropometrics
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmPose
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.kinematics.ArmState
import com.kinetism.domain.kinematics.ArmTracker
import com.kinetism.domain.kinematics.CalStep
import com.kinetism.domain.kinematics.HistorySample
import com.kinetism.domain.kinematics.SimArm
import com.kinetism.domain.math.Pt
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.SensorFrame
import com.kinetism.domain.sensor.Source
import com.kinetism.domain.sensor.TimedFrame
import com.kinetism.domain.sensor.Udp
import com.kinetism.sensor.SensorHub
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.min

/** What the live arm needs from the sensor connection: the app's [SensorHub], or a plain link in tests. */
interface SensorPort {
    fun source(): Source

    fun stats(): LinkStats

    /** Frames received since the previous call. The live arm is their only consumer. */
    fun drain(): List<TimedFrame>

    /** A simulated reading, through the same parser as Bluetooth data. Dropped unless the simulator is the source. */
    fun pushSimulated(
        upper: Quat,
        forearm: Quat?,
    )

    /** Switches the sensor input ([Source.NONE] disconnects). */
    fun connect(
        source: Source,
        udpPort: Int,
    )
}

private class HubPort(
    private val hub: SensorHub,
) : SensorPort {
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
    ) {
        when (source) {
            Source.BLUETOOTH -> hub.connectBluetooth()
            Source.WIFI -> hub.connectWifi(udpPort)
            Source.SIMULATOR -> hub.startSimulator()
            Source.NONE -> hub.disconnect()
        }
    }
}

/** The simulator's virtual arm, as its controls show it. */
data class SimSnapshot(
    val elevationDeg: Double = 0.0,
    val planeDeg: Double = 0.0,
    val elbowDeg: Double = 0.0,
)

sealed interface LiveArmEvent {
    /** Upper-arm frames came back after a gap: the hand moved unseen, so a game stroke must restart. */
    data object ResumedAfterGap : LiveArmEvent

    /** The calibration was dropped (another source, another Wi-Fi board, the simulator stopped). */
    data class CalibrationDiscarded(
        val reason: String,
    ) : LiveArmEvent
}

/**
 * One immutable snapshot of the live arm for Compose. Angles are degrees; [hand] is the smoothed
 * frontal-plane hand position in arm lengths (shoulder at the origin, x to the patient's side in
 * the mirror view, y up), as the games use it.
 */
data class LiveArmState(
    val side: Side,
    val source: Source = Source.NONE,
    val step: CalStep = CalStep.REST,
    /** Progress (0..1) of the pose being captured. */
    val captureProgress: Float = 0f,
    /** Calibration hint from the tracker ("Raise the arm further forward…"). */
    val message: String? = null,
    /** The arm moved while a pose was captured: the capture restarted. */
    val movingWarning: Boolean = false,
    val isCalibrated: Boolean = false,
    /** `false` after a rest-only calibration: elevation is exact, the heading estimated. */
    val headingMeasured: Boolean = false,
    val pose: ArmPose? = null,
    val hand: Pt? = null,
    /** The 3D arm for the latest pose (null until calibrated). */
    val skeleton: ArmSkeleton? = null,
    val peakElevationDeg: Double = 0.0,
    val peakElbowDeg: Double = 0.0,
    /** Posture at the elevation peak: shoulder attempts are graded on it. */
    val peakPose: ArmPose? = null,
    /** Posture at the elbow peak. */
    val peakElbowPose: ArmPose? = null,
    /** Lowest elevation since the attempt started (for the range of motion). */
    val troughElevationDeg: Double? = null,
    val troughElbowDeg: Double? = null,
    /** Upper-arm frames keep arriving (recording needs this). */
    val hasLiveData: Boolean = false,
    /** The newest upper-arm frame is younger than a quarter second (games follow the hand only then). */
    val hasFreshData: Boolean = false,
    /** Calibrated without the forearm sensor, or it stopped reporting. */
    val forearmMissing: Boolean = false,
    /** Angle trace of the last 15 s (tracker seconds). */
    val history: List<HistorySample> = emptyList(),
    /** Tracker time of the trace's right edge. */
    val historyNowSeconds: Double = 0.0,
    /** Increments every time frames resume after a gap (see [LiveArmEvent.ResumedAfterGap]). */
    val resumedCount: Int = 0,
    /**
     * Increments every time received frames lacked one of the two sensors, also when a later
     * frame in the same tick had both: the hand was not measured all the way through.
     */
    val handGapCount: Int = 0,
    /** Increments every time newly received frames measured the hand with both sensors. */
    val measurementCount: Int = 0,
    /** Why the calibration was dropped, until cleared or recalibrated. */
    val notice: String? = null,
    val sim: SimSnapshot = SimSnapshot(),
    /** The pose measured by frames received in this tick, for demo recording; null without new frames. */
    val measured: PoseSample? = null,
    val rotationCalibrated: Boolean = false,
    val capturingNeutral: Boolean = false,
    val neutralProgress: Float = 0f,
    /** Reliable forearm rotation (pronation positive), when the neutral is captured. */
    val forearmRotationDeg: Double? = null,
) {
    /** Simulator data: label it, and outside the demo never save it. */
    val simulated: Boolean get() = source == Source.SIMULATOR

    /** Live angle of [movement], when measurable. */
    fun current(movement: Movement): Double? = when (movement) {
        Movement.SHOULDER_ABDUCTION -> pose?.elevationDeg
        Movement.ELBOW_FLEXION -> pose?.elbowFlexionDeg
    }

    fun peak(movement: Movement): Double = when (movement) {
        Movement.SHOULDER_ABDUCTION -> peakElevationDeg
        Movement.ELBOW_FLEXION -> peakElbowDeg
    }

    fun peakPose(movement: Movement): ArmPose? = when (movement) {
        Movement.SHOULDER_ABDUCTION -> peakPose
        Movement.ELBOW_FLEXION -> peakElbowPose
    }

    /** Range of motion of the current attempt: its peak minus its lowest angle. */
    fun rangeOfMotion(movement: Movement): Double {
        val peak = peak(movement)
        val trough =
            when (movement) {
                Movement.SHOULDER_ABDUCTION -> troughElevationDeg
                Movement.ELBOW_FLEXION -> troughElbowDeg
            } ?: peak
        return (peak - trough).coerceAtLeast(0.0)
    }

    /**
     * The attempt as it stands, judged at its peak (desktop `Attempt`): what Record saves, and
     * what the live MMT estimate grades while the patient moves.
     */
    fun attempt(
        movement: Movement,
        arm: Anthropometrics,
        durationS: Double = 0.0,
    ): AttemptMeasure = AttemptMeasure(movement, side, peak(movement), peakPose(movement), rangeOfMotion(movement), durationS, arm)

    /** The trace of [movement] as (seconds before now, angle) pairs, oldest first. */
    fun trace(movement: Movement): List<Pair<Double, Double>> = history.mapNotNull { s ->
        val value =
            when (movement) {
                Movement.SHOULDER_ABDUCTION -> s.elevationDeg
                Movement.ELBOW_FLEXION -> s.elbowFlexionDeg
            }
        value?.let { (s.seconds - historyNowSeconds) to it }
    }
}

/** The pose [frame] measured, as a demonstration recording keeps it; null when it measured none. */
internal fun measuredPose(
    tracker: ArmTracker,
    frame: SensorFrame?,
): PoseSample? {
    if (frame == null || !tracker.isCalibrated() || !tracker.hasFreshData()) return null
    val sk = tracker.skeleton() ?: return null
    val forearm = sk.forearmMeasured && frame.forearm != null
    return PoseSample(
        t = 0L,
        upper = listOf(sk.upperDir.x, sk.upperDir.y, sk.upperDir.z),
        forearm = if (forearm) listOf(sk.forearmDir.x, sk.forearmDir.y, sk.forearmDir.z) else null,
        palm = if (forearm) listOf(sk.palmNormal.x, sk.palmNormal.y, sk.palmNormal.z) else null,
        rawUpper = frame.upper?.let { listOf(it.w, it.x, it.y, it.z) },
        rawForearm = frame.forearm?.let { listOf(it.w, it.x, it.y, it.z) },
    )
}

/**
 * The patient's live arm, shared app-wide (one per patient, see [LiveArms]): the domain
 * [ArmTracker] fed from the sensor hub, the source-switching rules of the desktop app and the
 * simulator's virtual arm.
 *
 * Rules (desktop `switch_source` / `note_wifi_sender` / `set_side`): connecting any sensor
 * source, another Wi-Fi board taking over, changing the measured side or stopping the simulator
 * drops the calibration, peaks and trace, so nothing measured under one setup is read under
 * another (and nothing the simulator produced outlives it).
 *
 * Threading: every method is meant for the main thread (Compose). Either let a screen call [run]
 * from a `LaunchedEffect` (see [rememberLiveArm]), or call [tick] yourself once per frame.
 *
 * Simulator control (games use it to drive the virtual hand): while the source is
 * [Source.SIMULATOR], each [tick] streams [simArm]'s quaternions at about 25 frames/s through
 * the same parser as Bluetooth data. Move it with [simSetAngles], [simSetHandTarget] (straight-
 * elbow pose whose hand projects onto `(x, up)` in arm lengths, x to the patient's side),
 * [simApplyState], [simRestPose] and [simForwardPose], or change [simArm] directly. Simulator data
 * must be labelled ([LiveArmState.simulated]); outside the demo it is practice only ([practiceOnly]).
 */
class LiveArm(
    private val port: SensorPort,
    /** The patient wearing the sensors; another patient gets another live arm. */
    val patientId: String,
    side: Side,
    private val clock: () -> Long = System::nanoTime,
) {
    /** The domain tracker. Read it on the main thread; change it through this class. */
    val tracker: ArmTracker = ArmTracker(side, clock)

    /** The simulator's virtual arm (desktop `SimDriver::arm`). Changes are streamed at the next [tick]. */
    val simArm: SimArm = SimArm(side)

    private val mutableState = MutableStateFlow(LiveArmState(side))
    val state: StateFlow<LiveArmState> = mutableState.asStateFlow()

    private val mutableEvents = MutableSharedFlow<LiveArmEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<LiveArmEvent> = mutableEvents.asSharedFlow()

    private var lastSource: Source = port.source()
    private var wifiSender: String? = null
    private var lastTickNanos: Long = clock()
    private var simAccumulator = 0.0
    private var wasCalibrated = false
    private var resumedCount = 0
    private var handGapCount = 0
    private var measurementCount = 0
    private var notice: String? = null
    private var history: List<HistorySample> = emptyList()
    private var historyNow = 0.0
    private var lastHistorySeconds = Double.NEGATIVE_INFINITY
    private var troughElevation: Double? = null
    private var troughElbow: Double? = null
    private var attemptStartedNanos: Long = clock()

    init {
        publish()
    }

    /** Connects [source] (the desktop `switch_source`): any new source needs a new calibration. */
    fun connect(
        source: Source,
        udpPort: Int = Udp.DEFAULT_PORT,
    ) {
        val previous = lastSource
        port.connect(source, udpPort)
        switched(previous, source)
        publish()
    }

    /** Disconnects; a real sensor's calibration is kept, the simulator's is dropped. */
    fun disconnect() = connect(Source.NONE)

    /**
     * One step: stream the simulator, drain the received frames, apply the source rules, feed the
     * tracker and publish the new [state].
     */
    fun tick(): LiveArmState {
        val now = clock()
        val elapsedNanos = now - lastTickNanos
        lastTickNanos = now
        val source = port.source()
        if (source != lastSource) switched(lastSource, source)
        if (elapsedNanos > STALE_BACKLOG_NANOS) {
            // Nobody tracked the arm for a while: what arrived meanwhile is no attempt or capture.
            port.drain()
        } else if (source == Source.SIMULATOR) {
            streamSimulator((elapsedNanos / NANOS_PER_SECOND).coerceIn(0.0, MAX_STEP_SECONDS))
        }
        val frames = port.drain()
        // After draining, so frames from a new board are never fed to the old calibration.
        noteWifiSender(port.stats().wifiSender)
        if (frames.any { it.frame.upper == null || it.frame.forearm == null }) handGapCount++
        if (frames.any { it.frame.upper != null && it.frame.forearm != null }) measurementCount++
        if (tracker.feed(frames)) {
            resumedCount++
            mutableEvents.tryEmit(LiveArmEvent.ResumedAfterGap)
        }
        if (frames.isNotEmpty()) scanHistory()
        return publish(frames.lastOrNull { it.frame.upper != null }?.frame)
    }

    /** Ticks every display frame until cancelled. Needs a frame clock: call it from a `LaunchedEffect`. */
    suspend fun run() {
        while (true) {
            withFrameNanos { }
            tick()
        }
    }

    /** The measured arm. Changing it recalibrates (the plane sign and heading depend on it). */
    fun setSide(side: Side) {
        if (tracker.side == side) return
        tracker.setSide(side)
        simArm.side = side
        simArm.clearScriptedShoulder()
        afterRecalibration()
        publish()
    }

    fun startRestCapture() {
        tracker.startRestCapture()
        publish()
    }

    fun startForwardCapture() {
        tracker.startForwardCapture()
        publish()
    }

    /** Rest-only calibration: elevation stays exact, the heading is estimated from the sensor mounting. */
    fun skipForwardPose() {
        tracker.skipForwardPose()
        publish()
    }

    fun recalibrate() {
        tracker.recalibrate()
        afterRecalibration()
        publish()
    }

    /** Starts a new attempt: peaks, the range-of-motion trough and the duration restart from now. */
    fun resetPeaks() {
        tracker.resetPeaks()
        startAttempt()
        publish()
    }

    /** Seconds since the attempt started (calibration, or the last [resetPeaks]). */
    fun attemptDurationSeconds(): Double = (clock() - attemptStartedNanos).coerceAtLeast(0L) / NANOS_PER_SECOND

    /** Neutral forearm capture for the 3D view and games (needs the arm calibration). */
    fun startNeutralCapture() {
        tracker.startNeutralCapture()
        publish()
    }

    fun clearNotice() {
        notice = null
        publish()
    }

    /** Simulator sliders; `null` leaves an angle as it is. Ends any scripted shoulder orientation. */
    fun simSetAngles(
        elevationDeg: Double? = null,
        planeDeg: Double? = null,
        elbowDeg: Double? = null,
    ) {
        simArm.clearScriptedShoulder()
        elevationDeg?.let { simArm.elevationDeg = it.coerceIn(0.0, 180.0) }
        planeDeg?.let { simArm.planeDeg = it.coerceIn(SIM_PLANE_MIN, SIM_PLANE_MAX) }
        elbowDeg?.let { simArm.elbowDeg = it.coerceIn(0.0, SIM_ELBOW_MAX) }
        publish()
    }

    /** Straight-elbow pose whose hand projects onto `(x, up)` (arm lengths; desktop mouse control). */
    fun simSetHandTarget(
        x: Double,
        up: Double,
    ) {
        simArm.setHandTarget(x, up)
        publish()
    }

    /** Shoulder, elbow and forearm rotation from a joint-space state (scripted movements). */
    fun simApplyState(state: ArmState) {
        simArm.applyState(state)
        publish()
    }

    /** Calibration step 1 for the simulator: arm hanging, elbow straight. */
    fun simRestPose() = simPreset(0.0, 0.0)

    /** Calibration step 2 for the simulator: arm 60 degrees forward, elbow straight. */
    fun simForwardPose() = simPreset(60.0, 90.0)

    private fun simPreset(
        elevationDeg: Double,
        planeDeg: Double,
    ) {
        simArm.clearScriptedShoulder()
        simArm.elevationDeg = elevationDeg
        simArm.planeDeg = planeDeg
        simArm.elbowDeg = 0.0
        simArm.pronationDeg = 0.0
        simArm.axialDeg = 0.0
        publish()
    }

    private fun streamSimulator(seconds: Double) {
        simAccumulator += seconds
        while (simAccumulator >= SIM_FRAME_SECONDS) {
            simAccumulator -= SIM_FRAME_SECONDS
            val (upper, forearm) = simArm.quats()
            port.pushSimulated(upper, forearm)
        }
    }

    private fun switched(
        previous: Source,
        next: Source,
    ) {
        lastSource = next
        wifiSender = null
        simAccumulator = 0.0
        val leavingSimulator = previous == Source.SIMULATOR && next != Source.SIMULATOR
        if (next != Source.NONE || leavingSimulator) {
            val hadCalibration = tracker.isCalibrated()
            tracker.recalibrate()
            afterRecalibration()
            if (hadCalibration) {
                val reason =
                    if (leavingSimulator) {
                        "The simulator stopped: its calibration and peaks were discarded."
                    } else {
                        "The sensor changed: calibrate again before measuring."
                    }
                notice = reason
                mutableEvents.tryEmit(LiveArmEvent.CalibrationDiscarded(reason))
            }
        }
    }

    /** Another Wi-Fi board took over: its mounting and heading are unknown (desktop `note_wifi_sender`). */
    private fun noteWifiSender(sender: String?) {
        if (sender == null) return
        val previous = wifiSender
        wifiSender = sender
        if (previous != null && previous != sender) {
            tracker.recalibrate()
            afterRecalibration()
            val reason = "New Wi-Fi sensor $sender: please recalibrate."
            notice = reason
            mutableEvents.tryEmit(LiveArmEvent.CalibrationDiscarded(reason))
        }
    }

    private fun afterRecalibration() {
        history = emptyList()
        troughElevation = null
        troughElbow = null
        wasCalibrated = false
    }

    private fun startAttempt() {
        attemptStartedNanos = clock()
        val pose = tracker.pose
        troughElevation = pose?.elevationDeg
        troughElbow = pose?.elbowFlexionDeg
    }

    /** New trace samples since the last scan: they lower the attempt's trough. */
    private fun scanHistory() {
        val samples = tracker.history
        for (i in samples.indices.reversed()) {
            val s = samples[i]
            if (s.seconds <= lastHistorySeconds) break
            troughElevation = troughElevation?.let { min(it, s.elevationDeg) } ?: s.elevationDeg
            s.elbowFlexionDeg?.let { e -> troughElbow = troughElbow?.let { min(it, e) } ?: e }
        }
        samples.lastOrNull()?.let { lastHistorySeconds = it.seconds }
        history = samples.toList()
        historyNow = tracker.nowSeconds()
    }

    private fun publish(frame: SensorFrame? = null): LiveArmState {
        val calibrated = tracker.isCalibrated()
        if (calibrated && !wasCalibrated) {
            // A fresh calibration starts the first attempt (the tracker reset its peaks).
            attemptStartedNanos = clock()
            notice = null
        }
        wasCalibrated = calibrated
        val next =
            LiveArmState(
                side = tracker.side,
                source = lastSource,
                step = tracker.step,
                captureProgress = tracker.progress(),
                message = tracker.message,
                movingWarning = tracker.movingWarning,
                isCalibrated = calibrated,
                headingMeasured = tracker.calibration?.headingMeasured == true,
                pose = tracker.pose,
                hand = tracker.hand,
                skeleton = if (calibrated) tracker.skeleton() else null,
                peakElevationDeg = tracker.peakElevation,
                peakElbowDeg = tracker.peakElbow,
                peakPose = tracker.peakPose,
                peakElbowPose = tracker.peakElbowPose,
                troughElevationDeg = troughElevation,
                troughElbowDeg = troughElbow,
                hasLiveData = tracker.hasLiveData(),
                hasFreshData = tracker.hasFreshData(),
                forearmMissing = tracker.forearmMissing(),
                history = history,
                historyNowSeconds = historyNow,
                resumedCount = resumedCount,
                handGapCount = handGapCount,
                measurementCount = measurementCount,
                notice = notice,
                measured = measuredPose(tracker, frame),
                sim = SimSnapshot(simArm.elevationDeg, simArm.planeDeg, simArm.elbowDeg),
                rotationCalibrated = tracker.hasRotationCalibration(),
                capturingNeutral = tracker.isCapturingNeutral(),
                neutralProgress = tracker.neutralProgress(),
                forearmRotationDeg = tracker.reliableRotationDeg(),
            )
        mutableState.value = next
        return next
    }

    companion object {
        /** About 25 simulated frames per second, like the Wi-Fi stream. */
        const val SIM_FRAME_SECONDS: Double = 0.04

        /** At most this much time is simulated per tick (a stalled frame must not burst packets). */
        const val MAX_STEP_SECONDS: Double = 0.1

        /** Frames older than this gap between ticks are dropped instead of tracked. */
        const val STALE_BACKLOG_NANOS: Long = 2_000_000_000L

        const val SIM_PLANE_MIN: Double = -60.0
        const val SIM_PLANE_MAX: Double = 120.0
        const val SIM_ELBOW_MAX: Double = 150.0

        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}

/**
 * The live arm of one [AppContainer]: one per patient, so the calibration survives moving
 * between the measurement, the games and the sensor screen. Asking for another patient
 * (re-strapped sensors) starts a fresh one. Main thread only.
 */
class LiveArms(
    private val hub: SensorHub,
) {
    private var current: LiveArm? = null

    fun get(patient: PatientRow): LiveArm {
        current?.let { if (it.patientId == patient.id) return it }
        val side = patient.affectedSide?.let(Side::fromKey) ?: Side.DEFAULT
        return LiveArm(HubPort(hub), patient.id, side).also { current = it }
    }
}

/** The signed-in patient's [LiveArm]; while [track] is true it is ticked every frame of this composition. */
@Composable
fun rememberLiveArm(
    deps: PatientDeps,
    track: Boolean = true,
): LiveArm {
    val arm = remember(deps.container, deps.patient.id) { deps.container.liveArms.get(deps.patient) }
    if (track) LaunchedEffect(arm) { arm.run() }
    return arm
}

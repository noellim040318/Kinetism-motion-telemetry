package com.kinetism.app.ui.games

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.kinetism.app.demo.DemoRecording
import com.kinetism.app.demo.GameEvaluation
import com.kinetism.app.demo.SessionEnd
import com.kinetism.app.ui.session.LiveArm
import com.kinetism.app.ui.session.LiveArmState
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.PatientRow
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.Game
import com.kinetism.domain.game.GameEvent
import com.kinetism.domain.game.Hand
import com.kinetism.domain.game.Mode
import com.kinetism.domain.game.ReachKind
import com.kinetism.domain.game.Stage
import com.kinetism.domain.game.pnf3d.Frame
import com.kinetism.domain.game.pnf3d.RepResult
import com.kinetism.domain.game.pnf3d.Round3d
import com.kinetism.domain.game.starsFor
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.kinematics.OrbitCamera
import com.kinetism.domain.kinematics.skeletonWithHand
import com.kinetism.domain.math.Vec3
import com.kinetism.domain.math.roundHalfAway
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.model.Patient
import com.kinetism.domain.model.SOURCE_ANDROID
import com.kinetism.domain.sim.Scenario
import com.kinetism.domain.voice.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import com.kinetism.domain.game.pnf3d.PnfEvent as Pnf3dEvent

enum class PlayStage { BRIEFING, PLAYING }

/** Camera presets of the game view (desktop `view_controls`), framed a little closer for a phone screen. */
enum class CameraView(
    val label: String,
) {
    STANDARD("Standard"),
    BEHIND("Behind"),
    FRONT("Front"),
    SIDE("Side"),
    TOP("Top"),
    ;

    /**
     * The orbit camera for this preset; the standard and side views look from the played arm's side.
     * The apple, small and in front of the chest, is framed closer.
     */
    fun camera(
        side: Side,
        level: GameLevel? = null,
    ): OrbitCamera {
        val (yaw, pitch) =
            when (this) {
                STANDARD -> side.sign * 0.45 to 0.25
                BEHIND -> 0.0 to 0.0
                FRONT -> PI to 0.0
                SIDE -> side.sign * PI / 2.0 to 0.0
                TOP -> 0.0 to 1.4
            }
        return if (level == GameLevel.APPLE_TRACE) {
            OrbitCamera(yaw = yaw, pitch = pitch, distance = APPLE_DISTANCE, target = Vec3(side.sign * 0.1, 0.45, 0.0))
        } else {
            OrbitCamera(yaw = yaw, pitch = pitch, distance = PHONE_DISTANCE, target = PHONE_TARGET)
        }
    }
}

private const val PHONE_DISTANCE = 3.1
private const val APPLE_DISTANCE = 2.3

/** Low enough that the hip end of a diagonal stays above the instruction line at the bottom. */
private val PHONE_TARGET = Vec3(0.0, 0.3, -0.3)

/** What a round needs from the screen; replaced whenever one of these changes. */
class PlayEnv(
    val arm: LiveArm,
    val isDemo: Boolean,
    val patient: PatientRow,
    /** App-lifetime scope: leaving the screen must never cancel a save. */
    val appScope: CoroutineScope,
    /** The patient's saved rounds (best score before, streak). */
    val history: List<GameSessionRow>,
    /** Stores a finished round (the repository's `saveGameSession`). */
    val save: suspend (GameSessionRow) -> Unit,
) {
    /** Demo only: a new movement recording for the round that starts, or null for none. */
    var record: (RoundSpec, LiveArmState) -> DemoRecording? = { _, _ -> null }
}

sealed interface SaveState {
    data class NotSaved(
        val reason: String,
    ) : SaveState

    data object Saving : SaveState

    data object Saved : SaveState

    data class Failed(
        val message: String,
    ) : SaveState
}

/** The finished round as the result card shows it. */
data class RoundResult(
    val title: String,
    val level: GameLevel,
    val scorePercent: Double,
    val stars: Int,
    val reps: Int,
    val cleanReps: Int,
    val maxElevationDeg: Double,
    val unlockLine: String?,
    /** The next level of the chain became available with this round. */
    val unlocked: Boolean,
    val save: SaveState,
    val clientId: String?,
)

/** Everything the HUD shows; replaced only when something visible changed. */
@Immutable
data class HudState(
    val countdown: Int? = null,
    val playing: Boolean = false,
    val finished: Boolean = false,
    val instruction: String = "",
    val feedback: List<String> = emptyList(),
    val hold: String? = null,
    val tracking: String? = null,
    val waiting: Boolean = false,
    val calibrated: Boolean = true,
    val simulated: Boolean = false,
    /** Reps done and prescribed (the tally); 0 of 0 when the mode has none. */
    val repDone: Int = 0,
    val repTotal: Int = 0,
    /** The running score ([runningScore]), null before the first rep, and its stars. */
    val scorePercent: Int? = null,
    val stars: Int = 0,
    /** Live shoulder angle and this round's best, when the arm is tracked. */
    val shoulderDeg: Int? = null,
    val bestDeg: Int? = null,
)

/** Time constant of the drawn arm's smoothing (desktop `SMOOTHING_SECONDS`); scoring uses raw data. */
private const val SMOOTHING_SECONDS = 0.05
private const val FEEDBACK_SECONDS = 3.5
private const val HUD_KEY_SIZE = 24

/** Autopilot hand speeds (arm lengths per second): reaching to targets, tracing the apple. */
private const val AUTO_REACH_SPEED = 0.8
private const val AUTO_TRACE_SPEED = 0.35

private val REST_HAND = Vec3(0.0, 0.05, -0.99)
private val DEFAULT_ANCHOR = Vec3(0.0, 0.55, -0.25)
private const val GOLD = 0xFFFFD54F.toInt()

/** Spoken when the patient stops a round because it hurts. */
const val PAIN_LINE = "Stopping now. Rest your arm, and tell your physiotherapist if it keeps hurting."
private const val WHITE = 0xFFFFFFFF.toInt()
private const val ACCENT = 0xFF57DBC4.toInt()

/**
 * One visit of the play screen (survives configuration changes): the round, its per-frame
 * update from the live arm (desktop `update_game_3d` / `update_game_reach`), voice, effects, the
 * HUD state and the result with its save.
 */
class PlaySession(
    /** Text-to-speech (null: silent). Released when the session is cleared. */
    private val speaker: GameSpeaker?,
) : ViewModel() {
    var stage by mutableStateOf(PlayStage.BRIEFING)
        private set
    var spec by mutableStateOf<RoundSpec?>(null)
        private set
    var game: Game? = null
        private set
    var paused by mutableStateOf(false)
        private set
    var confirmingExit by mutableStateOf(false)
        private set

    /** Simulator only: the virtual arm plays the round by itself (desktop scripted simulator). */
    var autoPlay by mutableStateOf(false)

    /** The physiotherapist confirmed being present (supervised resistance; covers one round). */
    var supervisorConfirmed by mutableStateOf(false)

    /** The last round ended with "It hurts, stop now": the briefing tells the patient to rest. */
    var stoppedForPain by mutableStateOf(false)
    var result by mutableStateOf<RoundResult?>(null)
        private set
    var hud by mutableStateOf(HudState())
        private set
    var cameraView by mutableIntStateOf(0)
        private set

    /** Bumped every frame: the scene redraws when it changes (draw phase only, no recomposition). */
    var frame by mutableLongStateOf(0L)
        private set

    var env: PlayEnv? = null

    /** Demo, real sensor: the patient chose to keep this movement for replay. */
    var keepMovement by mutableStateOf(false)

    /** The round stopped for pain had a recording, which is kept. */
    var keptOnPain by mutableStateOf(false)
        private set
    private var recording: DemoRecording? = null
    private var evaluation: GameEvaluation? = null
    private var recordedPause = false
    private var recordedReps = 0

    /** The activity's orientation before the game locked it upright (restored on leaving). */
    var originalOrientation: Int? = null

    val camera: OrbitCamera = OrbitCamera()
    val projector = Projector()
    val effects = Effects3d()
    val trail = Trail3d()
    val mesh = ArmMesh(FIGURE_CAPACITY)

    /** The display-smoothed arm (never used for scoring). */
    var shown: ArmSkeleton? = null
        private set
    var live: LiveArmState? = null
        private set
    var time: Double = 0.0
        private set
    var lastRep: RepResult? = null
        private set

    val voice = Voice(enabled = true, speaker = speaker)

    private var simulatorUsed = false
    private var lastResumed = 0
    private var lastHandGaps = 0
    private var lastMeasurement = 0

    /** Time on the newest pose that no later measurement has covered yet. */
    private var unconfirmed = 0.0
    private var feedback: List<String> = emptyList()
    private var feedbackLeft = 0.0
    private var feedbackVersion = 0
    private var autoTime = 0.0
    private var autoHand: Vec3? = null
    private var touchX = 0f
    private var touchY = 0f
    private var touchPending = false
    private var pausedBeforeExit = false
    private var shoulderDeg = Int.MIN_VALUE
    private var shoulderStamp = -1.0
    private var shownUpper: Vec3? = null
    private var shownForearm: Vec3? = null
    private var shownPalm: Vec3? = null
    private val hudKey = IntArray(HUD_KEY_SIZE)
    private val lastHudKey = IntArray(HUD_KEY_SIZE) { Int.MIN_VALUE }
    private var hudIndex = 0

    override fun onCleared() {
        // Left without ending: the recording stays marked as interrupted.
        recording?.close()
        speaker?.shutdown()
    }

    fun setVoiceEnabled(enabled: Boolean) {
        voice.enabled = enabled
        if (!enabled) speaker?.stop()
    }

    // ---- Round control

    /**
     * Starts a round of [spec]. Calibration always comes first: on an arm that is not calibrated
     * (never yet, or the sensor changed since) the briefing comes back, with its calibration step.
     */
    fun start(spec: RoundSpec) {
        val env = env ?: return
        this.spec = spec
        if (!env.arm.state.value.isCalibrated) {
            endRound()
            return
        }
        stoppedForPain = false
        keptOnPain = false
        closeRecording(SessionEnd.STOPPED)
        recording = env.record(spec, env.arm.state.value)
        recordedPause = false
        recordedReps = 0
        game = buildGame(spec)
        evaluation = game?.let { GameEvaluation.of(it, spec.level.key, env.arm.state.value.headingMeasured) }
        simulatorUsed = false
        lastResumed = env.arm.state.value.resumedCount
        lastHandGaps = env.arm.state.value.handGapCount
        lastMeasurement = env.arm.state.value.measurementCount
        unconfirmed = 0.0
        feedback = emptyList()
        feedbackLeft = 0.0
        feedbackVersion++
        lastRep = null
        autoTime = 0.0
        autoHand = null
        touchPending = false
        trail.clear()
        effects.clear()
        paused = false
        confirmingExit = false
        result = null
        lastHudKey.fill(Int.MIN_VALUE)
        applyCamera(CameraView.entries[cameraView], spec)
        stage = PlayStage.PLAYING
        voice.say(introLine(spec.level), true)
    }

    /** Ends the round without saving it and goes back to the briefing. */
    fun endRound() {
        closeRecording(SessionEnd.STOPPED)
        confirmingExit = false
        paused = false
        game = null
        result = null
        stage = PlayStage.BRIEFING
        speaker?.stop()
        effects.clear()
        trail.clear()
    }

    /**
     * "It hurts, stop now" (pause sheet): the round ends at once and is not saved, the voice says
     * to rest, and the briefing shows the safety advice. No confirmation: stopping for pain is
     * one tap once paused.
     */
    fun stopForPain() {
        if (game == null || result != null) return
        keptOnPain = recording != null
        closeRecording(SessionEnd.PAIN)
        endRound()
        stoppedForPain = true
        voice.say(PAIN_LINE, true)
    }

    /**
     * "Play again": a new round of the same exercise. A supervised round needs a new confirmation
     * first, and a lost calibration a new calibration (see [start]); both happen on the briefing.
     */
    fun playAgain() {
        val current = spec ?: return
        if (current.needsSupervisor && !supervisorConfirmed) endRound() else start(current)
    }

    fun togglePause() {
        val g = game ?: return
        if (g.stage == Stage.Finished) return
        paused = !paused
        if (paused) speaker?.stop()
    }

    /** The app went to the background: the round waits. */
    fun pauseForBackground() {
        val g = game ?: return
        if (stage == PlayStage.PLAYING && g.stage != Stage.Finished) paused = true
    }

    fun requestExit() {
        if (confirmingExit) return
        pausedBeforeExit = paused
        paused = true
        confirmingExit = true
    }

    fun cancelExit() {
        confirmingExit = false
        paused = pausedBeforeExit
    }

    /** Give up the current apple, or end a diagonal / reach round early. */
    fun skip() {
        val g = game ?: return
        if (g.stage == Stage.Finished) return
        val events = g.skip()
        val live = live
        for (e in events) onEvent(g, e, live)
    }

    fun cycleCamera() {
        cameraView = (cameraView + 1) % CameraView.entries.size
        spec?.let { applyCamera(CameraView.entries[cameraView], it) }
    }

    fun orbit(
        dYaw: Double,
        dPitch: Double,
    ) = camera.orbit(dYaw, dPitch)

    fun zoom(amount: Double) = camera.zoom(amount)

    private fun applyCamera(
        view: CameraView,
        spec: RoundSpec,
    ) {
        val preset = view.camera(spec.side, spec.level)
        camera.yaw = preset.yaw
        camera.pitch = preset.pitch
        camera.distance = preset.distance
        camera.target = preset.target
        camera.fovDeg = preset.fovDeg
    }

    /** Simulator: the finger at a canvas pixel moves the virtual hand (applied on the next frame). */
    fun simTouch(
        x: Float,
        y: Float,
    ) {
        touchX = x
        touchY = y
        touchPending = true
    }

    // ---- Per frame

    /** One display frame: smoothing, the simulator, the round, effects and the HUD. */
    fun step(
        live: LiveArmState,
        dt: Double,
    ) {
        time += dt
        this.live = live
        effects.update(dt)
        if (feedbackLeft > 0.0) {
            feedbackLeft = max(0.0, feedbackLeft - dt)
            if (feedbackLeft == 0.0) {
                feedback = emptyList()
                feedbackVersion++
            }
        }
        smoothArm(live, dt)
        val env = env
        val game = game
        val spec = spec
        if (stage == PlayStage.PLAYING && game != null && env != null && spec != null) {
            val resumed = live.resumedCount != lastResumed || live.handGapCount != lastHandGaps
            lastResumed = live.resumedCount
            lastHandGaps = live.handGapCount
            if (live.simulated) {
                simulatorUsed = true
                driveSimulator(env.arm, game, live, spec.side, dt)
            }
            if (isPracticeRound(spec.warmup, simulatorUsed, env.isDemo)) game.practice = true
            if (game.stage != Stage.Finished) {
                if (paused) {
                    // The hand moves unseen during a pause: the next stroke starts fresh.
                    game.interrupt()
                    trail.clear()
                    unconfirmed = 0.0
                } else {
                    advance(game, live, dt, resumed)
                }
            }
            record(game, live)
            updateHud(game, live)
        }
        frame++
    }

    private fun record(
        game: Game,
        live: LiveArmState,
    ) {
        val recording = recording ?: return
        if (paused != recordedPause) {
            recordedPause = paused
            recording.mark(if (paused) "pause" else "resume")
        }
        if (paused) return
        live.measured?.let(recording::pose)
        evaluation?.tick(recording.elapsedMs(), live.measured, live.handGapCount)
        val reps = repTally(game).first
        if (reps > recordedReps) {
            recordedReps = reps
            recording.mark("rep", "Repetition $reps")
        }
    }

    private fun closeRecording(status: String) {
        val game = game
        val tally = game?.let(::repTally)
        recording?.let { keepEvaluation(it, status, tally?.second ?: 0) }
        recording?.finish(status, tally?.first ?: 0, tally?.second ?: 0)
        recording = null
    }

    private fun keepEvaluation(
        recording: DemoRecording,
        status: String,
        reps: Int,
    ) {
        val evaluation = evaluation ?: return
        evaluation.close(recording.elapsedMs(), status)
        recording.evaluated(evaluation.attempts, status, 1, reps)
        this.evaluation = null
    }

    private fun advance(
        game: Game,
        live: LiveArmState,
        dt: Double,
        resumed: Boolean,
    ) {
        val following = live.hasFreshData
        val elevation = live.pose?.elevationDeg ?: 0.0
        val measured = live.measurementCount != lastMeasurement
        lastMeasurement = live.measurementCount
        if (resumed) unconfirmed = 0.0
        when (val mode = game.mode) {
            is Mode.Pnf3d -> {
                val round = mode.round
                // The forearm rotation travels with the frame only when the round assesses it.
                val rotation = if (round.config.rotation != null) live.forearmRotationDeg else null
                val frame = if (following) live.skeleton?.let { Frame.fromSkeleton(it, rotation) } else null
                trail.push(frame?.bladeTip)
                if (frame == null || resumed) game.interrupt()
                val (events, raw) = game.update3d(frame, elevation, credit(frame != null, measured, dt))
                for (e in raw) onRaw(round, e)
                for (e in events) onEvent(game, e, live)
            }

            is Mode.Reach -> {
                val round = mode.round
                val target = round.current()
                val hand = if (following) measuredHand(live) else null
                if (hand == null || resumed) game.interrupt()
                for (e in game.updateReach(hand, elevation, credit(hand != null, measured, dt))) {
                    if (e == GameEvent.TargetReached && target != null) {
                        val at = target.anchor(round.reach)
                        effects.burst(at, ACCENT)
                        effects.popup(at + Vec3(0.0, 0.0, 0.1), "+10", GOLD, false)
                    }
                    onEvent(game, e, live)
                }
            }

            is Mode.Apple3d -> {
                val hand = if (following) measuredHand(live) else null
                if (hand == null || resumed) game.interrupt()
                for (e in game.updateApple3d(hand, elevation, credit(hand != null, measured, dt))) onEvent(game, e, live)
            }

            is Mode.Apple, is Mode.Pnf -> {}
        }
    }

    /**
     * The time a round may count this frame. A pose stays on screen for a moment after the last
     * measurement, and that moment alone must not complete a hold: while the hand is followed,
     * time is counted only when a newer measurement arrives, and dropped if none does.
     */
    private fun credit(
        following: Boolean,
        measured: Boolean,
        dt: Double,
    ): Double {
        if (!following) {
            unconfirmed = 0.0
            return dt
        }
        unconfirmed += dt
        if (!measured) return 0.0
        return unconfirmed.also { unconfirmed = 0.0 }
    }

    /**
     * The hand, only while the forearm is measured: without it the skeleton's wrist is where a
     * straight arm would be, which is for drawing and never for scoring (as `Frame.fromSkeleton`).
     */
    private fun measuredHand(live: LiveArmState): Hand? = live.skeleton?.takeIf { it.forearmMeasured }?.let { Hand.fromWrist(it.wrist) }

    private fun onRaw(
        round: Round3d,
        event: Pnf3dEvent,
    ) {
        rawVoiceLine(event)?.let { voice.say(it.text, it.urgent) }
        feedbackLines(event)?.let(::showFeedback)
        when (event) {
            is Pnf3dEvent.Sliced -> {
                val radius = round.fruits.firstOrNull { it.pos == event.pos }?.radius ?: 0.1
                effects.slice(event.pos, event.kind, radius, cutAngle())
                effects.popup(event.pos + Vec3(0.0, 0.0, 0.12), "+100", WHITE, false)
            }

            is Pnf3dEvent.RepScored -> {
                lastRep = event.result
            }

            else -> {}
        }
    }

    private fun onEvent(
        game: Game,
        event: GameEvent,
        live: LiveArmState?,
    ) {
        voiceLine(event)?.let { voice.say(it.text, it.urgent) }
        when (event) {
            is GameEvent.TraceMilestone -> {
                live?.skeleton?.wrist?.let { effects.popup(it + Vec3(0.0, 0.0, 0.12), "${event.percent}%", WHITE, false) }
            }

            GameEvent.ReachedTop -> {
                (game.mode as? Mode.Pnf3d)?.round?.trajectory?.end?.let {
                    effects.burst(it, GOLD)
                    effects.popup(it + Vec3(0.0, 0.0, 0.14), "TOP!", GOLD, false)
                }
            }

            is GameEvent.Apple3dDone -> {
                (game.mode as? Mode.Apple3d)?.round?.tracer?.path?.let { path ->
                    val center = centroid(path.points)
                    effects.burst(center, GOLD)
                    effects.popup(center, "+${(event.score * 100.0).roundHalfAway().toLong()}", GOLD, true)
                }
            }

            is GameEvent.Finished -> {
                finish(game, event)
            }

            else -> {}
        }
    }

    private fun showFeedback(lines: List<String>) {
        feedback = lines
        feedbackLeft = FEEDBACK_SECONDS
        feedbackVersion++
    }

    /** Direction of the blade's last movement in the frontal plane (the cut through the fruit). */
    private fun cutAngle(): Double {
        val n = trail.count
        if (n < 2) return 0.6
        val dx = trail.x(n - 1) - trail.x(n - 2)
        val dz = trail.z(n - 1) - trail.z(n - 2)
        return if (dx == 0.0 && dz == 0.0) 0.6 else atan2(dz, dx)
    }

    // ---- The end of a round

    private fun finish(
        game: Game,
        event: GameEvent.Finished,
    ) {
        val env = env ?: return
        val spec = spec ?: return
        val now = Instant.now()
        val patient = env.patient
        val session = game.toSession(domainPatient(patient), now, SOURCE_ANDROID)
        live?.measured?.let { recording?.pose(it) }
        // The repetition that ends the round is marked here: the recording closes before the frame does.
        val done = repTally(game).first
        if (done > recordedReps) recording?.mark("rep", "Repetition $done")
        recording?.let {
            evaluation?.tick(it.elapsedMs(), live?.measured, live?.handGapCount ?: lastHandGaps)
            keepEvaluation(it, SessionEnd.COMPLETED, repTally(game).second)
        }
        recording?.finish(
            SessionEnd.COMPLETED,
            session.reps,
            repTally(game).second,
            session.scorePercent,
            "${session.cleanReps} of ${session.reps} clean",
        )
        recording = null
        val clientId = UUID.randomUUID().toString()
        val decision = decideSave(session, spec.item, spec.warmup, simulatorUsed, env.isDemo, clientId)
        val row = decision.row
        val saved = row != null
        val bestBefore = bestScoreBefore(env.history, spec.item?.exerciseKey ?: spec.level.key)
        val unlocked = saved && unlockedNow(spec.level, bestBefore, session.scorePercent)
        result =
            RoundResult(
                title = spec.title,
                level = spec.level,
                scorePercent = session.scorePercent,
                stars = session.stars,
                reps = session.reps,
                cleanReps = session.cleanReps,
                maxElevationDeg = session.maxElevationDeg,
                unlockLine = unlockLine(spec.level, session.scorePercent, bestBefore, saved),
                unlocked = unlocked,
                save = if (row != null) SaveState.Saving else SaveState.NotSaved(decision.notSavedReason ?: PRACTICE_NOT_SAVED),
                clientId = row?.clientId,
            )
        val line = finishedLine(event.score, event.stars, practice = !saved, unlocked = unlocked)
        voice.say(line.text, line.urgent)
        if (spec.needsSupervisor) supervisorConfirmed = false
        if (row != null) save(env, row)
    }

    private fun save(
        env: PlayEnv,
        row: GameSessionRow,
    ) {
        val store = env.save
        env.appScope.launch(Dispatchers.Main) {
            val outcome =
                try {
                    store(row)
                    SaveState.Saved
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SaveState.Failed(e.message ?: "This phone could not store the round.")
                }
            val current = result
            if (current != null && current.clientId == row.clientId) result = current.copy(save = outcome)
        }
    }

    // ---- The simulator's virtual hand

    private fun driveSimulator(
        arm: LiveArm,
        game: Game,
        live: LiveArmState,
        side: Side,
        dt: Double,
    ) {
        if (touchPending) {
            touchPending = false
            autoPlay = false
            if (!projector.ready) return
            val target = projector.pointAtDepthOf(touchX, touchY, touchAnchor(game)) ?: return
            autoHand = target
            arm.simApplyState(reachState(target, side))
            return
        }
        if (!autoPlay || paused || game.stage == Stage.Finished) return
        when (val mode = game.mode) {
            is Mode.Pnf3d -> {
                // The reference movement of the diagonal, started at "Go" (desktop scripted scenario).
                val scenario = if (game.level == GameLevel.PNF_D1) Scenario.D1_FLEXION else Scenario.D2_FLEXION
                if (game.stage == Stage.Playing) autoTime += dt
                arm.simApplyState(scenario.sampleFor(mode.round.config, autoTime).state)
            }

            is Mode.Reach -> {
                val round = mode.round
                moveAutoHand(arm, live, round.current()?.anchor(round.reach) ?: REST_HAND, AUTO_REACH_SPEED * dt, side)
            }

            is Mode.Apple3d -> {
                val round = mode.round
                if (round.pause <= 0.0) moveAutoHand(arm, live, round.tracer.goal(), AUTO_TRACE_SPEED * dt, side)
            }

            is Mode.Apple, is Mode.Pnf -> {}
        }
    }

    private fun moveAutoHand(
        arm: LiveArm,
        live: LiveArmState,
        goal: Vec3,
        maxStep: Double,
        side: Side,
    ) {
        val from = autoHand ?: live.skeleton?.wrist ?: REST_HAND
        val next = approach(from, goal, maxStep)
        autoHand = next
        arm.simApplyState(reachState(next, side))
    }

    /** Where the finger's depth comes from: the path point nearest the finger, or the current target. */
    private fun touchAnchor(game: Game): Vec3 = when (val mode = game.mode) {
        is Mode.Pnf3d -> {
            val path = mode.round.trajectory
            var best = path.start
            var bestDistance = Double.POSITIVE_INFINITY
            for (i in 0..48) {
                val p = path.point(i / 48.0)
                val d = projector.distanceToRay(touchX, touchY, p)
                if (d < bestDistance) {
                    bestDistance = d
                    best = p
                }
            }
            best
        }

        is Mode.Reach -> {
            mode.round.current()?.anchor(mode.round.reach) ?: DEFAULT_ANCHOR
        }

        is Mode.Apple3d -> {
            mode.round.tracer.path.points.minByOrNull { projector.distanceToRay(touchX, touchY, it) } ?: DEFAULT_ANCHOR
        }

        is Mode.Apple, is Mode.Pnf -> {
            DEFAULT_ANCHOR
        }
    }

    // ---- Drawn arm

    private fun smoothArm(
        live: LiveArmState,
        dt: Double,
    ) {
        val pose = live.pose
        val sk = live.skeleton
        if (!live.isCalibrated) {
            shown = null
            shownUpper = null
            shownForearm = null
            shownPalm = null
            return
        }
        if (pose == null || sk == null) return
        val alpha = 1.0 - exp(-dt / SMOOTHING_SECONDS)
        val upper = blend(shownUpper, pose.upperDir, alpha)
        val forearmNow = pose.forearmDir
        val previousForearm = shownForearm
        val forearm =
            when {
                forearmNow == null -> null
                previousForearm == null -> forearmNow
                else -> blend(previousForearm, forearmNow, alpha)
            }
        val palm = blend(shownPalm, sk.palmNormal, alpha)
        shownUpper = upper
        shownForearm = forearm
        shownPalm = palm
        shown = skeletonWithHand(upper, forearm, palm, live.side)
    }

    // ---- HUD

    private fun put(value: Int) {
        if (hudIndex < HUD_KEY_SIZE) hudKey[hudIndex++] = value
    }

    private fun updateHud(
        game: Game,
        live: LiveArmState,
    ) {
        // Shoulder angle: a few updates a second are enough to read.
        if (time - shoulderStamp >= 0.25 || shoulderStamp < 0.0) {
            shoulderStamp = time
            shoulderDeg = live.pose?.elevationDeg?.takeIf { it.isFinite() }?.roundToInt() ?: Int.MIN_VALUE
        }
        hudIndex = 0
        val stage = game.stage
        val countdown = (stage as? Stage.Countdown)?.let { ceil(it.secondsLeft).toInt() }
        val running = runningScore(game)
        val score = running?.let(::safeRound)
        val stars = running?.let(::starsFor) ?: 0
        put(
            when (stage) {
                is Stage.Countdown -> 0
                Stage.Playing -> 1
                Stage.Finished -> 2
            },
        )
        put(countdown ?: -1)
        put(feedbackVersion)
        put(shoulderDeg)
        put(safeRound(game.maxElevation))
        put(score ?: -1)
        put(stars)
        put(if (live.hasLiveData) 1 else 0)
        put(if (live.hasFreshData) 1 else 0)
        put(if (live.isCalibrated) 1 else 0)
        put(if (live.simulated) 1 else 0)
        put(if (live.pose?.forearmDir == null) 1 else 0)
        when (val mode = game.mode) {
            is Mode.Pnf3d -> {
                val r = mode.round
                put(r.scoredReps())
                put(r.fruits.count { it.sliced })
                put(r.phase.ordinal)
            }

            is Mode.Reach -> {
                val r = mode.round
                put(r.rep)
                put(r.index)
                put(r.hits)
                put((r.hold * 10.0).toInt())
            }

            is Mode.Apple3d -> {
                val r = mode.round
                put(r.done)
                put(safeRound(r.tracer.coverage() * 100.0))
                put(if (r.pause > 0.0) 1 else 0)
                put(if (r.tracer.started) 1 else 0)
            }

            is Mode.Apple, is Mode.Pnf -> {}
        }
        var same = true
        for (i in 0 until HUD_KEY_SIZE) {
            if (i >= hudIndex) hudKey[i] = 0
            if (hudKey[i] != lastHudKey[i]) same = false
        }
        if (same) return
        hudKey.copyInto(lastHudKey)
        val playing = stage == Stage.Playing
        val tally = repTally(game)
        val hold =
            (game.mode as? Mode.Reach)?.round?.takeIf { playing && it.kind == ReachKind.ISOMETRIC }?.let {
                String.format(Locale.ROOT, "Held %.1f of %.0f seconds", it.hold, it.kind.holdSeconds())
            }
        hud =
            HudState(
                countdown = countdown,
                playing = playing,
                finished = stage == Stage.Finished,
                instruction = if (playing) instructionText(game) else "",
                feedback = feedback,
                hold = hold,
                tracking = if (playing) trackingMessage(live, game.mode) else null,
                waiting = !live.hasLiveData,
                calibrated = live.isCalibrated,
                simulated = live.simulated,
                repDone = tally.first,
                repTotal = tally.second,
                scorePercent = score,
                stars = stars,
                shoulderDeg = shoulderDeg.takeIf { it != Int.MIN_VALUE },
                bestDeg = safeRound(game.maxElevation).takeIf { shoulderDeg != Int.MIN_VALUE },
            )
    }
}

private fun safeRound(value: Double): Int = if (value.isFinite()) value.roundToInt() else 0

private fun blend(
    old: Vec3?,
    new: Vec3,
    alpha: Double,
): Vec3 = old?.let { (it + (new - it).scale(alpha)).normalized() } ?: new

private fun centroid(points: List<Vec3>): Vec3 {
    if (points.isEmpty()) return DEFAULT_ANCHOR
    var x = 0.0
    var y = 0.0
    var z = 0.0
    for (p in points) {
        x += p.x
        y += p.y
        z += p.z
    }
    val n = points.size.toDouble()
    return Vec3(x / n, y / n, z / n)
}

/** The domain patient a session record names (only its id and name are used). */
fun domainPatient(row: PatientRow): Patient = Patient(
    id = row.id,
    name = row.fullName,
    code = row.patientCode,
    arm = null,
    affectedSide = row.affectedSide?.let(Side::fromKey),
    updatedAt = null,
)

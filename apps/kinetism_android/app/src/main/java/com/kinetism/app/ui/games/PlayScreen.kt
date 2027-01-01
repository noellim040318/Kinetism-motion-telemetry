package com.kinetism.app.ui.games

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kinetism.app.demo.startDemoRecording
import com.kinetism.app.settings.Settings
import com.kinetism.app.ui.PatientDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.patient.patientPlans
import com.kinetism.app.ui.session.LiveArm
import com.kinetism.app.ui.session.LiveArmState
import com.kinetism.app.ui.session.SensorStatusCard
import com.kinetism.app.ui.session.SimSnapshot
import com.kinetism.app.ui.session.SimulatorControls
import com.kinetism.app.ui.session.practiceOnly
import com.kinetism.app.ui.session.rememberLiveArm
import com.kinetism.app.ui.session.sensorStatus
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.CalStep
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.plans.Plan
import com.kinetism.sensor.SensorSnapshot
import com.kinetism.ui.body.CalibrationPose
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.LoadingBox
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.RoundIconButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.icons.KinIcons
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Play one exercise of the approved plan (or the [WARMUP_APPLE_ID] warm-up): the exercise in
 * pictures with its safety notes, the sensor and a calibration step, then the 3D game, upright,
 * with voice encouragement, and the result. Plan rounds with real sensors (or anything in the
 * demo) are saved; the simulator in a real account and the warm-up are practice only.
 */
@Composable
fun PlayScreen(
    deps: PatientDeps,
    planItemId: String,
    onBack: () -> Unit,
    onConnectSensor: () -> Unit,
) {
    val context = LocalContext.current
    val session = viewModel { PlaySession(AndroidSpeaker(context.applicationContext)) }
    val arm = rememberLiveArm(deps, track = false)
    val repository = deps.repository
    val patient = deps.patient
    val side = remember(patient.affectedSide) { patient.affectedSide?.let(Side::fromKey) ?: Side.DEFAULT }
    val planFlow = remember(repository, patient.id) { repository.plans(patient.id) }
    val measurementFlow = remember(repository, patient.id) { repository.measurements(patient.id) }
    val historyFlow = remember(repository, patient.id) { repository.gameSessions(patient.id) }
    val planRows by planFlow.collectAsStateWithLifecycle<List<PlanRow>?>(initialValue = null)
    val measurements by measurementFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val history by historyFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val settings by deps.container.settings.settings.collectAsStateWithLifecycle(initialValue = Settings())
    val env =
        remember(arm, deps.isDemo, patient, repository, history) {
            PlayEnv(arm, deps.isDemo, patient, deps.container.scope, history, repository::saveGameSession)
        }
    LaunchedEffect(settings.voiceEnabled) { session.setVoiceEnabled(settings.voiceEnabled) }
    LaunchedEffect(arm, side) { arm.setSide(side) }
    val target =
        remember(planRows, planItemId) {
            if (planItemId == WARMUP_APPLE_ID) PlayTarget.Warmup else planRows?.let { resolvePlayTarget(planItemId, it, Instant.now()) }
        }
    SideEffect {
        val record = { spec: RoundSpec, live: LiveArmState ->
            if (spec.warmup) {
                null
            } else {
                val plan = (target as? PlayTarget.Exercise)?.plan
                deps.startDemoRecording(spec.level.key, spec.title, plan?.version, live, session.keepMovement, plan?.id)
            }
        }
        env.record = record
        session.env = env
    }
    // The screen ticks the live arm itself, then steps the round with that same state.
    LaunchedEffect(arm, session) {
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 0.0 else ((now - last) / 1_000_000_000.0).coerceIn(0.0, 0.1)
            last = now
            session.step(arm.tick(), dt)
        }
    }
    val rom = remember(measurements, side) { bestAbductionPeak(measurements, side) }
    val spec = remember(target, side, rom) { target?.let { roundSpec(it, side, rom) } }
    val result = session.result
    val planToday =
        remember(planRows, history, result, target) {
            result?.let { r ->
                val plan = (target as? PlayTarget.Exercise)?.plan ?: planRows?.let { patientPlans(it, Instant.now()).current }
                val zone = ZoneId.systemDefault()
                planToday(plan, history, session.spec?.item?.id, r.clientId?.takeIf { r.save !is SaveState.Failed }, LocalDate.now(zone), zone)
            }
        }

    if (session.stage == PlayStage.PLAYING && session.spec != null) {
        GameStage(
            session,
            deps.isDemo,
            onDone = {
                session.endRound()
                onBack()
            },
            planToday = planToday,
        )
        return
    }
    val sensor by deps.container.sensorHub.snapshot.collectAsStateWithLifecycle()
    val calFlow = remember(arm) { arm.state.map(CalView::of).distinctUntilChanged() }
    val cal by calFlow.collectAsStateWithLifecycle(initialValue = remember(arm) { CalView.current(arm) })
    val stats = remember(history, spec) { spec?.takeIf { !it.warmup }?.let { roundStats(history, it.level.key) } }
    var howOpen by rememberSaveable { mutableStateOf(false) }
    KScaffold(
        title = spec?.title ?: "Play",
        subtitle = "${side.label} arm",
        onBack = onBack,
        actions = {
            if (spec != null) {
                RoundIconButton(
                    KinIcons.Info,
                    if (howOpen) "Hide how it works" else "How it works and the helper's steps",
                    { howOpen = !howOpen },
                    Modifier.padding(end = 8.dp),
                )
            }
        },
    ) {
        when {
            target == null -> {
                LoadingBox(Modifier.height(220.dp), text = "Loading your plan…")
            }

            target is PlayTarget.Unavailable || spec == null -> {
                val unavailable = target as? PlayTarget.Unavailable
                EmptyState(
                    unavailable?.title ?: "Nothing to play",
                    unavailable?.message ?: "This exercise cannot be played.",
                    action = { PrimaryButton("Back", onBack) },
                )
            }

            else -> {
                Briefing(
                    spec = spec,
                    plan = (target as? PlayTarget.Exercise)?.plan,
                    stats = stats,
                    howOpen = howOpen,
                    session = session,
                    arm = arm,
                    cal = cal,
                    sensor = sensor,
                    isDemo = deps.isDemo,
                    onConnectSensor = onConnectSensor,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

/** The calibration facts the briefing shows, changing far less often than the live arm. */
@Immutable
private data class CalView(
    val side: Side,
    val step: CalStep,
    val progress: Float,
    val message: String?,
    val movingWarning: Boolean,
    val isCalibrated: Boolean,
    val headingMeasured: Boolean,
    val hasLiveData: Boolean,
    val simulated: Boolean,
    val notice: String?,
    val forearmMissing: Boolean,
    val rotationCalibrated: Boolean,
    val capturingNeutral: Boolean,
    val neutralProgress: Float,
    val sim: SimSnapshot,
) {
    companion object {
        /** A snapshot of the arm's calibration now: only the starting value before the flow emits. */
        fun current(arm: LiveArm): CalView = of(arm.state.value)

        fun of(s: LiveArmState): CalView = CalView(
            side = s.side,
            step = s.step,
            progress = quantize(s.captureProgress),
            message = s.message,
            movingWarning = s.movingWarning,
            isCalibrated = s.isCalibrated,
            headingMeasured = s.headingMeasured,
            hasLiveData = s.hasLiveData,
            simulated = s.simulated,
            notice = s.notice,
            forearmMissing = s.forearmMissing,
            rotationCalibrated = s.rotationCalibrated,
            capturingNeutral = s.capturingNeutral,
            neutralProgress = quantize(s.neutralProgress),
            sim = s.sim,
        )

        private fun quantize(p: Float): Float = (p * 20f).roundToInt() / 20f
    }
}

/**
 * The exercise screen before a round: the picture and the move, the facts, the stills and the
 * last rounds, how it works behind the info button ([howOpen]), then the sensor and the
 * calibration (ticked chips once both are ready), the stop line and Start.
 */
@Composable
private fun Briefing(
    spec: RoundSpec,
    plan: Plan?,
    stats: RoundStats?,
    howOpen: Boolean,
    session: PlaySession,
    arm: LiveArm,
    cal: CalView,
    sensor: SensorSnapshot,
    isDemo: Boolean,
    onConnectSensor: () -> Unit,
) {
    ExerciseHero(spec.level.key, moveCue(spec.level), plan?.let { p -> spec.item?.let { planPosition(p, it) } })
    ExerciseFacts(spec, stats)
    if (spec.warmup) Pill("Practice · never saved", tone = Tone.PENCIL)
    spec.item?.resistanceNote?.takeIf { it.isNotBlank() }?.let {
        Banner("Resistance (your physiotherapist applies it): $it", tone = Tone.WARN)
    }
    if (howOpen) HowItWorks(spec)
    HowToMove(spec.level.key, moveSteps(spec.level))
    stats?.let { LastRounds(it.last) }
    if (session.stoppedForPain) {
        Banner(
            "You stopped because it hurt, and the round was not saved. Rest your arm. If the pain does not settle, or comes back, tell your physiotherapist before you play again.",
            tone = Tone.ERROR,
            actionLabel = "OK",
            onAction = { session.stoppedForPain = false },
        )
    }
    if (spec.needsSupervisor) SupervisorCard(session)
    val link = sensor.stats
    val linkLive = sensor.state.isLive() && (link.packets == 0L || link.upperPresent)
    if (!linkLive) {
        SensorStatusCard(sensorStatus(sensor.source, sensor.state, link), footer = { PrimaryButton("Connect sensor", onConnectSensor) })
    }
    if (cal.simulated) {
        Banner(
            if (isDemo) {
                "SIMULATOR: not real sensors. In the demo its rounds are saved to the demo only, labelled as simulator data."
            } else {
                "SIMULATOR: not real sensors. Rounds are practice only and never saved."
            },
            tone = Tone.WARN,
        )
    }
    cal.notice?.let { Banner(it, tone = Tone.WARN, actionLabel = "OK", onAction = arm::clearNotice) }
    if (session.keptOnPain) Banner("The movement up to the stop is kept for your physiotherapist to replay.", tone = Tone.INFO)
    if (isDemo && !spec.warmup && !cal.simulated) KeepMovementRow(session.keepMovement) { session.keepMovement = it }
    if (cal.isCalibrated) {
        ReadyCard(cal, arm, spec.level, linkLive, onConnectSensor)
    } else {
        if (linkLive) SensorLive(cal.hasLiveData, onConnectSensor)
        CalibrationCard(cal, arm, linkLive, spec.level)
    }
    Banner("Stop if it hurts, or if you feel dizzy or very tired. Tell your physio.", tone = Tone.ERROR)
    val practice = spec.warmup || practiceOnly(cal.simulated, isDemo)
    val reason =
        when {
            !linkLive && !cal.hasLiveData -> "Connect a sensor first."
            !cal.isCalibrated -> "Calibrate first so your hand can drive the game."
            !cal.hasLiveData -> "No live sensor data: check that the sensor is switched on."
            spec.needsSupervisor && !session.supervisorConfirmed -> "Confirm that your physiotherapist is here."
            else -> null
        }
    PrimaryButton(
        if (practice) "Start practice round" else "Start",
        { session.start(spec) },
        enabled = reason == null,
        icon = Icons.Filled.PlayArrow,
    )
    Text(
        reason ?: "The game fills the screen, upright. Pause, skip or exit at any time.",
        style = MaterialTheme.typography.bodySmall,
        color = if (reason != null) Kin.Warn else Kin.Muted,
    )
}

/** The sensor is live (calibration still to do): its chip and the way to another sensor. */
@Composable
private fun SensorLive(
    hasLiveData: Boolean,
    onChangeSensor: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SensorChip(hasLiveData)
        Spacer(Modifier.weight(1f))
        QuietButton("Change sensor", onChangeSensor)
    }
}

@Composable
private fun SensorChip(hasLiveData: Boolean) {
    if (hasLiveData) Pill("Sensor", tone = Tone.GOOD) else Pill("No data", tone = Tone.WARN)
}

/** Demo with a real sensor: recording a person's movement is their choice, off until ticked. */
@Composable
internal fun KeepMovementRow(
    keep: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = keep, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = keep,
            onCheckedChange = null,
            colors = CheckboxDefaults.colors(checkedColor = Kin.Accent, checkmarkColor = Kin.OnPrimary),
        )
        Spacer(Modifier.width(8.dp))
        Text("Keep this movement on this phone for my physiotherapist to replay", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SupervisorCard(session: PlaySession) {
    KCard {
        Text("This exercise has resistance. Your physiotherapist must be here.", style = MaterialTheme.typography.titleSmall)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = session.supervisorConfirmed, role = Role.Checkbox, onValueChange = { session.supervisorConfirmed = it }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = session.supervisorConfirmed,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(checkedColor = Kin.Accent, checkmarkColor = Kin.OnPrimary),
            )
            Spacer(Modifier.width(8.dp))
            Text("My physiotherapist is here with me", style = MaterialTheme.typography.bodyLarge)
        }
        Text("The confirmation covers one round.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
    }
}

@Composable
private fun CalibrationCard(
    cal: CalView,
    arm: LiveArm,
    linkLive: Boolean,
    level: GameLevel,
) {
    val firstStep = cal.step == CalStep.REST || cal.step == CalStep.CAPTURING_REST
    val capturing = cal.step == CalStep.CAPTURING_REST || cal.step == CalStep.CAPTURING_FORWARD
    KCard {
        SectionHeader("Calibrate the sensors", eyebrow = "Before you play")
        Spacer(Modifier.height(4.dp))
        Text(
            if (level == GameLevel.SUPINE) {
                "${cal.side.label} arm. Lie on your back for the supine lift, so rest is the arm by your side. " +
                    "Each step needs about one second of holding still."
            } else {
                "${cal.side.label} arm. Sit upright. Each step needs about one second of holding still."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = Kin.Muted,
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill(if (firstStep) "1 · Rest" else "1 · Rest ✓", tone = if (firstStep) Tone.INFO else Tone.GOOD)
            Pill("2 · Forward", tone = if (firstStep) Tone.NEUTRAL else Tone.INFO)
        }
        Spacer(Modifier.height(8.dp))
        CalibrationPose(step = if (firstStep) 1 else 2, active = true, height = 150.dp)
        Spacer(Modifier.height(8.dp))
        Text(
            if (firstStep) {
                "Step 1: arm relaxed and hanging straight down by the side, elbow straight, palm facing the thigh."
            } else {
                "Step 2: raise the arm straight forward (at least 25°, about 60° is ideal), elbow straight. A helper may support the arm."
            },
            style = MaterialTheme.typography.bodyLarge,
        )
        if (cal.simulated) {
            Text(
                "Simulator: place the virtual arm with ${if (firstStep) "Rest pose" else "Forward pose"} below, then capture.",
                style = MaterialTheme.typography.bodySmall,
                color = Kin.Muted,
            )
        }
        Spacer(Modifier.height(10.dp))
        if (capturing) {
            LinearProgressIndicator(
                progress = { cal.progress },
                modifier = Modifier.fillMaxWidth().height(10.dp),
                color = Kin.Accent,
                trackColor = Kin.SurfaceHi,
            )
            Spacer(Modifier.height(6.dp))
            Text("Hold still…", style = MaterialTheme.typography.titleSmall)
            if (cal.movingWarning) {
                Text("Movement detected - restarting. Hold still.", style = MaterialTheme.typography.bodyMedium, color = Kin.Warn)
            }
        } else {
            PrimaryButton(
                if (firstStep) "Capture rest pose" else "Capture forward pose",
                { if (firstStep) arm.startRestCapture() else arm.startForwardCapture() },
                enabled = linkLive,
            )
            if (!firstStep) {
                Spacer(Modifier.height(8.dp))
                SecondaryButton("Skip (elevation only)", arm::skipForwardPose, Modifier.fillMaxWidth())
                Text(
                    "Uses the sensor's mounting to estimate the heading. The games are less precise.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Kin.Faint,
                )
            }
        }
        cal.message?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium, color = Kin.Warn)
        }
        if (cal.step != CalStep.REST) QuietButton("Start calibration again", arm::recalibrate)
    }
    if (cal.simulated) SimulatorControls(arm, cal.sim)
}

/**
 * Calibrated: the sensor and the calibration as ticked chips, any note on how well the hand is
 * placed (no forward pose, no forearm sensor, the optional forearm neutral for the diagonals),
 * and the ways to another sensor or a new calibration.
 */
@Composable
private fun ReadyCard(
    cal: CalView,
    arm: LiveArm,
    level: GameLevel,
    linkLive: Boolean,
    onChangeSensor: () -> Unit,
) {
    val diagonal = level == GameLevel.PNF_D1 || level == GameLevel.PNF_D2
    KCard {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (linkLive) SensorChip(cal.hasLiveData)
            Pill("Calibrated", tone = Tone.GOOD)
        }
        if (!cal.headingMeasured) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Calibrated without the forward pose: the hand's position in 3D is estimated, so targets may feel slightly off.",
                style = MaterialTheme.typography.bodySmall,
                color = Kin.Faint,
            )
        }
        if (cal.forearmMissing) {
            Spacer(Modifier.height(6.dp))
            Text(
                "The forearm sensor is not reporting: this exercise needs it to place the hand.",
                style = MaterialTheme.typography.bodyMedium,
                color = Kin.Warn,
            )
        }
        if (diagonal && !cal.simulated && !cal.rotationCalibrated) {
            Spacer(Modifier.height(8.dp))
            if (cal.capturingNeutral) {
                LinearProgressIndicator(
                    progress = { cal.neutralProgress },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = Kin.Accent,
                    trackColor = Kin.SurfaceHi,
                )
                Text("Hold still: elbow straight, thumb pointing forward…", style = MaterialTheme.typography.bodyMedium)
            } else {
                SecondaryButton("Set forearm neutral (optional)", arm::startNeutralCapture, Modifier.fillMaxWidth())
                Text(
                    "Elbow straight, thumb pointing forward. It lets the 3D hand turn with your forearm; it is not scored.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Kin.Faint,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (linkLive) QuietButton("Change sensor", onChangeSensor)
            QuietButton("Calibrate again", arm::recalibrate)
        }
    }
}

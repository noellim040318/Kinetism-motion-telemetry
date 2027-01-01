package com.kinetism.app.ui.demo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.kinetism.app.demo.DemoRecording
import com.kinetism.app.demo.Dose
import com.kinetism.app.demo.EvaluatorEvent
import com.kinetism.app.demo.FunctionalTask
import com.kinetism.app.demo.MovementEvaluator
import com.kinetism.app.demo.Outcome
import com.kinetism.app.demo.SessionEnd
import com.kinetism.app.demo.TARGET_RADIUS
import com.kinetism.app.demo.between
import com.kinetism.app.demo.startDemoRecording
import com.kinetism.app.demo.taskProfile
import com.kinetism.app.ui.PatientDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.games.KeepMovementRow
import com.kinetism.app.ui.session.LiveArm
import com.kinetism.app.ui.session.LiveArmState
import com.kinetism.app.ui.session.rememberLiveArm
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.kinematics.ArmState
import com.kinetism.domain.kinematics.CalStep
import com.kinetism.domain.kinematics.JointPose
import com.kinetism.domain.sensor.Source
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID
import kotlin.math.ceil

private enum class TaskStage { READY, RUNNING, DONE }

/** Seconds the demonstration takes from one position to the next. */
private const val DEMO_STEP_S = 1.6

/** Seconds the simulator's automatic movement takes between two positions. */
private const val AUTO_MOVE_S = 1.2

/** The demonstration pose [t] seconds in. A picture of the movement, never a recording. */
internal fun demonstrationState(
    task: FunctionalTask,
    side: Side,
    t: Double,
): ArmState {
    val poses = task.steps.map { it.pose.state(side) }
    val phase = (t / DEMO_STEP_S).coerceAtLeast(0.0)
    val from = poses[phase.toInt() % poses.size]
    val to = poses[(phase.toInt() + 1) % poses.size]
    val f = (phase - phase.toInt()).let { it * it * (3 - 2 * it) }
    return ArmState(from.humerus.slerp(to.humerus, f), from.elbowDeg + (to.elbowDeg - from.elbowDeg) * f, 0.0)
}

/** One everyday-task exercise of the approved plan. */
@Composable
fun TaskScreen(
    deps: PatientDeps,
    plan: PlanRow,
    item: PlanItemRow,
    task: FunctionalTask,
    onBack: () -> Unit,
    onConnectSensor: () -> Unit,
) {
    val arm = rememberLiveArm(deps, track = false)
    val side = remember(deps.patient.affectedSide) { deps.patient.affectedSide?.let(Side::fromKey) ?: Side.DEFAULT }
    val dose =
        remember(plan.id, item.exerciseKey) {
            deps.container.demoRecords.dose(plan.id, item.exerciseKey)
                ?: Dose(item.exerciseKey, item.prescribedSets ?: 1, item.prescribedReps ?: 3, item.prescribedDurationS ?: 3)
        }
    val scope = rememberCoroutineScope()
    var stage by remember { mutableStateOf(TaskStage.READY) }
    var run by remember { mutableStateOf<MovementEvaluator?>(null) }
    var restUntilNanos by remember { mutableLongStateOf(0L) }
    var lastOutcome by remember { mutableStateOf<Outcome?>(null) }
    var recording by remember { mutableStateOf<DemoRecording?>(null) }
    var keep by remember { mutableStateOf(false) }
    var supervised by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }
    var paused by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(arm.state.value) }
    var frame by remember { mutableLongStateOf(0L) }
    var revision by remember { mutableLongStateOf(0L) }
    var demoTime by remember { mutableStateOf(0.0) }
    var startedNanos by remember { mutableLongStateOf(0L) }
    val prescribed = dose.sets * dose.reps

    fun elapsedMs() = (System.nanoTime() - startedNanos) / 1_000_000L
    val needsPhysio = task.supervised || task.needsConfirmation || item.assistanceMode == "supervised_resistance"

    fun finish(status: String) {
        val r = run ?: return
        val rec = recording
        recording = null
        live.measured?.let { rec?.pose(it) }
        r.stop(elapsedMs(), status)
        rec?.evaluated(r.attempts, status, dose.sets, dose.reps)
        rec?.finish(status, r.completeCount, prescribed, summary = "${r.completeCount} of $prescribed repetitions")
        auto = false
        if (status == SessionEnd.COMPLETED) {
            val row =
                GameSessionRow(
                    clientId = UUID.randomUUID().toString(),
                    patientId = deps.patient.id,
                    planItemId = item.id.orEmpty(),
                    gameName = task.title,
                    exerciseKey = item.exerciseKey,
                    assistanceMode = item.assistanceMode,
                    reps = r.completeCount,
                    cleanReps = r.completeCount,
                    durationS = (System.nanoTime() - startedNanos) / 1e9,
                    dataSource = if (live.simulated) MeasurementRow.DATA_SOURCE_SIMULATOR else MeasurementRow.DATA_SOURCE_LIVE,
                    recordedAt = Instant.now().toString(),
                )
            deps.container.scope.launch { deps.repository.saveGameSession(row) }
        }
    }
    DisposableEffect(Unit) {
        // Leaving the screen ends the recording: it is kept, marked as stopped early.
        onDispose {
            val r = run
            val rec = recording
            if (r != null && rec != null) {
                r.stop(elapsedMs(), SessionEnd.STOPPED)
                rec.evaluated(r.attempts, SessionEnd.STOPPED, dose.sets, dose.reps)
                rec.finish(SessionEnd.STOPPED, r.completeCount, prescribed)
            }
            recording = null
        }
    }
    LaunchedEffect(arm, side) { arm.setSide(side) }
    /** What an event of the evaluator means for the screen and the recording. */
    fun apply(
        events: List<EvaluatorEvent>,
        r: MovementEvaluator,
    ) {
        if (EvaluatorEvent.ATTEMPT_DONE !in events) return
        val attempt = r.attempts.last()
        lastOutcome = attempt.outcome
        if (attempt.outcome == Outcome.COMPLETE) {
            recording?.mark("rep", "Repetition ${r.completeCount}")
            restUntilNanos = System.nanoTime() + dose.restS * 1_000_000_000L
        }
        if (r.completeCount >= prescribed) {
            finish(SessionEnd.COMPLETED)
            stage = TaskStage.DONE
        }
    }
    LaunchedEffect(arm) {
        var last = 0L
        var from: ArmState? = null
        var to: ArmState? = null
        var shown: ArmState? = null
        var travel = 0.0
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 0.0 else ((now - last) / 1e9).coerceIn(0.0, 0.1)
            last = now
            val r = run
            val resting = System.nanoTime() < restUntilNanos
            if (stage == TaskStage.RUNNING && r != null && !paused && auto && arm.state.value.simulated && !r.awaitingConfirmation && !resting) {
                // The simulator follows the exercise's own joint path, never a shortcut.
                val next = if (r.armed || r.isAttempting) r.goal.state else r.profile.start
                if (next != to) {
                    val sim = arm.state.value.sim
                    from = shown ?: JointPose(sim.planeDeg, sim.elevationDeg, 0.0, sim.elbowDeg, 0.0).state(side)
                    to = next
                    travel = 0.0
                }
                travel = (travel + dt / AUTO_MOVE_S).coerceAtMost(1.0)
                shown = between(from ?: next, next, travel * travel * (3 - 2 * travel)).also(arm::simApplyState)
            } else if (!auto) {
                to = null
                shown = null
            }
            val s = arm.tick()
            live = s
            frame++
            if (stage == TaskStage.READY) demoTime += dt
            if (stage != TaskStage.RUNNING || r == null || paused) continue
            s.measured?.let {
                recording?.pose(it)
                if (!resting) apply(r.push(elapsedMs(), it), r)
            }
            revision++
        }
    }

    KScaffold(title = task.title, subtitle = "${side.label} arm", onBack = onBack) {
        val r = run
        revision
        val showDemo = stage == TaskStage.READY
        FigureView(
            side,
            {
                if (showDemo) {
                    demonstrationState(task, side, demoTime).skeleton(side)
                } else {
                    live.skeleton
                }
            },
            height = 340.dp,
            frame = { frame },
        ) { p ->
            val shown: ArmSkeleton? = if (showDemo) demonstrationState(task, side, demoTime).skeleton(side) else live.skeleton
            val index = r?.goalIndex ?: 0
            val step = task.steps[index]
            val hand = shown?.takeIf { it.forearmMeasured }?.wrist
            drawProp(p, task.prop, hand ?: task.steps.first().target(side), index.toFloat() / task.steps.size)
            if (stage == TaskStage.RUNNING && r != null) {
                if (!r.armed && !r.isAttempting) {
                    drawTarget(p, r.profile.start.skeleton(side).wrist, TARGET_RADIUS, 0f)
                } else if (!step.hidden) {
                    val need = r.holdNeededS
                    val held = if (r.awaitingConfirmation) {
                        1f
                    } else if (need > 0) {
                        (r.heldS / need).toFloat()
                    } else {
                        0f
                    }
                    drawTarget(p, step.target(side), TARGET_RADIUS, held)
                }
            }
        }
        when (stage) {
            TaskStage.READY -> {
                Text("Demonstration. ${task.activity}", style = MaterialTheme.typography.bodyLarge)
                KCard(Modifier.fillMaxWidth()) {
                    KeyValue("Prescribed", "${dose.sets} × ${dose.reps} reps")
                    KeyValue("Hold", "${dose.holdS} s")
                    KeyValue("Rest", "${dose.restS} s")
                    KeyValue("Per week", "${dose.timesPerWeek}")
                }
                if (needsPhysio) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = supervised, role = Role.Checkbox) { supervised = it },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = supervised, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        Text("My physiotherapist is here with me")
                    }
                }
                SensorSetup(arm, live, onConnectSensor) { scope.launch { calibrateSimulator(arm) } }
                if (live.isCalibrated && !live.simulated) KeepMovementRow(keep) { keep = it }
                val reason =
                    when {
                        !live.isCalibrated -> "Calibrate the sensor first."
                        !live.hasFreshData -> "No live sensor data."
                        live.forearmMissing -> "This exercise needs the forearm sensor to place your hand."
                        needsPhysio && !supervised -> "Confirm that your physiotherapist is here."
                        else -> null
                    }
                PrimaryButton(
                    "Start",
                    {
                        run =
                            MovementEvaluator(
                                taskProfile(task, side),
                                side,
                                headingMeasured = live.headingMeasured,
                                prescribedHoldS = dose.holdS.toDouble(),
                                repsPerSet = dose.reps,
                            )
                        recording = deps.startDemoRecording(item.exerciseKey, task.title, plan.version, live, keep, plan.id)
                        startedNanos = System.nanoTime()
                        restUntilNanos = 0L
                        lastOutcome = null
                        paused = false
                        stage = TaskStage.RUNNING
                    },
                    enabled = reason == null,
                )
                reason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Kin.Warn) }
                Banner("Stop if it hurts, or if you feel dizzy or very tired. Tell your physio.", tone = Tone.ERROR)
            }

            TaskStage.RUNNING -> {
                if (r != null) {
                    val restLeft = (restUntilNanos - System.nanoTime()) / 1e9
                    val returning =
                        (r.goal.state.skeleton(side).wrist - r.profile.start.skeleton(side).wrist).length() <= TARGET_RADIUS
                    Text(
                        when {
                            restLeft > 0.0 -> "Rest · ${ceil(restLeft).toInt()} s"
                            !r.armed && !r.isAttempting -> "Move to the start position"
                            else -> r.goal.cue
                        },
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    val done = r.completeCount
                    Text(
                        "Set ${minOf(done / dose.reps + 1, dose.sets)} of ${dose.sets} · Repetition ${minOf(done % dose.reps + 1, dose.reps)} of ${dose.reps}",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text("Completed $done of $prescribed", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
                    LinearProgressIndicator(
                        progress = { done.toFloat() / prescribed },
                        modifier = Modifier.fillMaxWidth().height(10.dp),
                        color = Kin.Accent,
                        trackColor = Kin.SurfaceHi,
                    )
                    val feedback =
                        when {
                            !live.hasFreshData -> "Movement not measured: the exercise is waiting."
                            live.forearmMissing -> "Forearm measurement unavailable."
                            r.violation != null -> "Different movement detected."
                            r.isAttempting && r.holdNeededS >= 1.0 && r.heldS > 0.0 -> "Hold the position."
                            r.isAttempting && returning -> "Return to the starting position."
                            !r.isAttempting && lastOutcome == Outcome.INCOMPLETE -> "Movement incomplete."
                            !r.isAttempting && lastOutcome == Outcome.INCORRECT -> "Different movement detected."
                            else -> null
                        }
                    feedback?.let {
                        val calm = it == "Hold the position." || it == "Return to the starting position."
                        Banner(it, tone = if (calm) Tone.INFO else Tone.WARN)
                    }
                    if (r.awaitingConfirmation) {
                        val words = task.steps[r.goalIndex].confirm.orEmpty()
                        PrimaryButton("Physiotherapist: $words", {
                            recording?.mark("confirm", words)
                            apply(r.confirm(elapsedMs()), r)
                            revision++
                        })
                    }
                    if (live.simulated) {
                        SecondaryButton(
                            if (auto) "Stop automatic simulator movement" else "Move the simulator automatically",
                            { auto = !auto },
                            Modifier.fillMaxWidth(),
                        )
                    }
                    SecondaryButton(if (paused) "Resume" else "Pause", {
                        paused = !paused
                        if (paused) run?.pause()
                        recording?.mark(if (paused) "pause" else "resume")
                    }, Modifier.fillMaxWidth())
                    QuietButton("End now", {
                        finish(SessionEnd.STOPPED)
                        stage = TaskStage.READY
                    }, Modifier.fillMaxWidth())
                    QuietButton("It hurts, stop now", {
                        finish(SessionEnd.PAIN)
                        stage = TaskStage.READY
                    }, Modifier.fillMaxWidth(), color = Kin.Error)
                }
            }

            TaskStage.DONE -> {
                Banner("Done: ${r?.completeCount ?: 0} repetitions. Saved for your physiotherapist.", tone = Tone.GOOD)
                PrimaryButton("Back to my exercises", onBack)
                QuietButton("Do it again", { stage = TaskStage.READY })
            }
        }
    }
}

/** The simulator's two calibration poses, one tap. */
private suspend fun calibrateSimulator(arm: LiveArm) {
    arm.connect(Source.SIMULATOR)
    arm.simRestPose()
    arm.state.first { it.hasFreshData }
    arm.startRestCapture()
    arm.state.first { it.step == CalStep.FORWARD }
    arm.simForwardPose()
    arm.startForwardCapture()
}

@Composable
private fun SensorSetup(
    arm: LiveArm,
    live: LiveArmState,
    onConnectSensor: () -> Unit,
    onSimulator: () -> Unit,
) {
    if (live.isCalibrated) {
        Banner(if (live.simulated) "SIMULATOR ready: not real sensors." else "Sensor calibrated.", tone = if (live.simulated) Tone.WARN else Tone.GOOD)
        QuietButton("Calibrate again", arm::recalibrate)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryButton("Use the simulator (demo)", onSimulator)
        SecondaryButton("Connect a sensor", onConnectSensor, Modifier.fillMaxWidth())
        if (live.hasLiveData && !live.simulated) {
            val rest = live.step == CalStep.REST || live.step == CalStep.CAPTURING_REST
            Text(if (rest) "Arm hanging by your side, elbow straight." else "Raise the straight arm forward, about 60°.")
            SecondaryButton(
                if (rest) "Capture rest pose" else "Capture forward pose",
                { if (rest) arm.startRestCapture() else arm.startForwardCapture() },
                Modifier.fillMaxWidth(),
            )
        }
        live.message?.let { Text(it, color = Kin.Warn) }
    }
}

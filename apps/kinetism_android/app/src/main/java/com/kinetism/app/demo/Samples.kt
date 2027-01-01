package com.kinetism.app.demo

import com.kinetism.app.ui.session.measuredPose
import com.kinetism.data.demo.DemoIds
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmState
import com.kinetism.domain.kinematics.ArmTracker
import com.kinetism.domain.kinematics.CalStep
import com.kinetism.domain.kinematics.JointPose
import com.kinetism.domain.kinematics.SimArm
import com.kinetism.domain.sensor.SensorFrame
import com.kinetism.domain.sensor.TimedFrame
import java.io.File
import java.time.Duration
import java.time.Instant

/*
 * The preloaded demonstration recordings. Nobody performed them: a simulated arm is moved
 * through scripted poses, its sensor readings go through the app's own tracker, recorder and
 * evaluator, and the outcomes are whatever the evaluator finds.
 */

const val SAMPLE_LABEL: String = "Simulated demonstration recording"

private const val FRAME_MS = 40L

/** What the script asks of one repetition; the evaluator judges what was actually produced. */
enum class Script { FULL, PARTIAL, WRONG, GAP }

private data class Sample(
    val id: String,
    val exerciseKey: String,
    val title: String,
    val daysAgo: Long,
    val holdS: Int,
    val reps: List<Script>,
)

private fun scripts(
    full: Int,
    partial: Int = 0,
    wrong: Int = 0,
    gap: Int = 0,
): List<Script> {
    val list = MutableList(full) { Script.FULL }
    // Spread the other kinds through the set, as a tiring patient would.
    val others = List(partial) { Script.PARTIAL } + List(wrong) { Script.WRONG } + List(gap) { Script.GAP }
    others.forEachIndexed { i, script -> list.add(((i + 1) * (full + 1) / (others.size + 1) + i).coerceAtMost(list.size), script) }
    return list
}

private val SAMPLES =
    listOf(
        Sample("sample-d1-flexion", "pnf_d1", "D1 flexion", 3, 0, scripts(full = 6, partial = 3, wrong = 1)),
        Sample("sample-d2-flexion", "pnf_d2", "D2 flexion", 2, 0, scripts(full = 8, partial = 1, wrong = 1)),
        Sample("sample-cup", Technique.T04.key, "Lift the cup", 1, 3, scripts(full = 9, partial = 1)),
        Sample("sample-sensor-gap", "pnf_d1", "D1 flexion with a sensor gap", 4, 0, scripts(full = 3, gap = 1)),
    )

val SAMPLE_IDS: List<String> = SAMPLES.map { it.id }

/** A simulated arm wearing two simulated sensors, on its own clock. */
private class Rig(
    val side: Side,
) {
    private var nanos = 1_000_000_000L
    private val sim = SimArm(side)
    val tracker = ArmTracker(side) { nanos }
    var startNanos = 0L
        private set
    var state: ArmState = JointPose.REST.state(side)
        private set

    val nowNanos: Long get() = nanos
    val ms: Long get() = (nanos - startNanos) / 1_000_000L

    fun frame(): SensorFrame {
        nanos += FRAME_MS * 1_000_000L
        val (upper, forearm) = sim.quats()
        val frame = SensorFrame(upper = upper, forearm = forearm)
        tracker.feed(listOf(TimedFrame(frame, nanos)))
        return frame
    }

    fun calibrate() {
        tracker.startRestCapture()
        var guard = 0
        while (tracker.step != CalStep.FORWARD && guard++ < 500) frame()
        sim.elevationDeg = 60.0
        sim.planeDeg = 90.0
        tracker.startForwardCapture()
        while (!tracker.isCalibrated() && guard++ < 1000) frame()
        check(tracker.isCalibrated()) { "The sample arm could not be calibrated: ${tracker.message}" }
    }

    fun moveTo(next: ArmState) {
        state = next
        sim.applyState(next)
    }

    fun start() {
        startNanos = nanos
    }

    /** Time passes with no frames at all. */
    fun silence(ms: Long) {
        nanos += ms * 1_000_000L
    }
}

private class Take(
    val rig: Rig,
    val recorder: SessionRecorder,
    val evaluator: MovementEvaluator,
) {
    private var marked = 0

    fun step() {
        val frame = rig.frame()
        val sample = measuredPose(rig.tracker, frame) ?: return
        recorder.sample(rig.nowNanos, sample)
        evaluator.push(rig.ms, sample)
        if (evaluator.completeCount > marked) {
            marked = evaluator.completeCount
            recorder.mark(rig.nowNanos, "rep", "Repetition $marked")
        }
    }

    fun move(
        to: ArmState,
        ms: Long,
        gapAtHalf: Boolean = false,
    ) {
        val from = rig.state
        val frames = (ms / FRAME_MS).toInt().coerceAtLeast(1)
        for (i in 1..frames) {
            val f = i.toDouble() / frames
            rig.moveTo(between(from, to, f * f * (3 - 2 * f)))
            if (gapAtHalf && i == frames / 2) rig.silence(1_600)
            step()
        }
    }

    fun rest(ms: Long) = repeat((ms / FRAME_MS).toInt()) { step() }
}

private fun perform(
    take: Take,
    script: Script,
    side: Side,
    holdS: Int,
) {
    val profile = take.evaluator.profile
    val goals = profile.goals
    when (script) {
        Script.FULL, Script.GAP -> {
            for ((i, goal) in goals.withIndex()) {
                take.move(goal.state, 700, gapAtHalf = script == Script.GAP && i == 1)
                val hold = if (goal.prescribedHold) holdS.toDouble() else goal.holdS
                take.rest(((hold + 0.3) * 1000).toLong())
            }
        }
        Script.PARTIAL -> {
            // Through the first half of the movement, then back.
            val reached = goals.size / 2
            for (goal in goals.take(reached)) {
                take.move(goal.state, 700)
                take.rest(((goal.holdS + 0.3) * 1000).toLong())
            }
            take.move(between(take.rig.state, goals[reached].state, 0.4), 500)
        }
        Script.WRONG -> {
            // The arm goes straight out to the side and up: off the diagonal.
            take.move(JointPose(-20.0, 110.0, 0.0, 10.0, 0.0).state(side), 1_000)
            take.rest(300)
        }
    }
    take.move(profile.start, 900)
    take.rest(1_000)
}

private fun seed(
    store: DemoSessionStore,
    sample: Sample,
    now: Instant,
) {
    val side = Side.RIGHT
    val rig = Rig(side)
    rig.calibrate()
    val profile = checkNotNull(profileFor(sample.exerciseKey, side))
    rig.moveTo(profile.start)
    repeat(10) { rig.frame() }
    rig.start()
    val startedAt = now.minus(Duration.ofDays(sample.daysAgo)).toString()
    val header =
        SessionHeader(
            id = sample.id,
            patientId = DemoIds.PATIENT_A,
            exerciseKey = sample.exerciseKey,
            title = sample.title,
            movement = sample.exerciseKey,
            planVersion = null,
            side = side.key,
            source = "simulator",
            startedAt = startedAt,
            headingMeasured = true,
            rotationCalibrated = false,
        )
    val evaluator = MovementEvaluator(profile, side, prescribedHoldS = sample.holdS.toDouble(), repsPerSet = sample.reps.size)
    val take = Take(rig, store.begin(header, rig.startNanos), evaluator)
    take.rest(800)
    for (script in sample.reps) perform(take, script, side, sample.holdS)
    evaluator.stop(rig.ms, SessionEnd.COMPLETED)
    take.recorder.finish(rig.nowNanos, SessionEnd.COMPLETED, evaluator.completeCount, sample.reps.size, summary = SAMPLE_LABEL)
    // Written last: its presence is what marks the sample as complete.
    store.saveEvaluation(
        SessionEvaluation(
            sessionId = sample.id,
            patientId = DemoIds.PATIENT_A,
            exerciseKey = sample.exerciseKey,
            title = sample.title,
            planId = null,
            planVersion = null,
            side = side.key,
            startedAt = startedAt,
            origin = SessionEvaluation.SAMPLE,
            source = "simulator",
            sets = 1,
            reps = sample.reps.size,
            status = SessionEnd.COMPLETED,
            attempts = evaluator.attempts,
        ),
    )
}

/**
 * Adds the sample recordings that are missing; nothing else is written or changed. With
 * [onlyFirstTime], does nothing once they have been added before.
 */
fun seedSamples(
    store: DemoSessionStore,
    directory: File,
    now: Instant = Instant.now(),
    onlyFirstTime: Boolean = false,
): Int {
    val marker = File(directory, "samples-v$PROFILE_VERSION.seeded")
    if (onlyFirstTime && marker.exists()) return 0
    val missing = SAMPLES.filterNot { File(directory, "${it.id}.eval.json").exists() }
    for (sample in missing) seed(store, sample, now)
    directory.mkdirs()
    marker.writeText(SAMPLE_LABEL)
    return missing.size
}

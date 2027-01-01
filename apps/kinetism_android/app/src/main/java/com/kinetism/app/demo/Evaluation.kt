package com.kinetism.app.demo

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.PnfConfig
import com.kinetism.domain.game.pnf3d.PnfPattern
import com.kinetism.domain.kinematics.ArmState
import com.kinetism.domain.kinematics.JointPose
import com.kinetism.domain.kinematics.skeleton
import com.kinetism.domain.math.Vec3
import com.kinetism.domain.math.toDegrees
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/*
 * Rule-based evaluation of one exercise from measured arm poses. One engine for the live
 * screen, for recorded sessions and for the sample recordings, so the three always agree.
 *
 * It judges only what two segment orientations show. It never infers force, contraction,
 * relaxation, assistance, grip or trunk movement. Nothing here is clinically validated.
 */

const val PROFILE_VERSION: Int = 1

/** Unvalidated demonstration settings. Change them here; they are not clinical criteria. */
data class Tolerances(
    /** Wrist distance (arm lengths) that counts as "at" a position. Same as the task targets. */
    val target: Double = TARGET_RADIUS,
    /** An attempt begins when the wrist is this far from the start position. */
    val leave: Double = 0.22,
    /** Wrist distance from the prescribed path that means another movement. */
    val offPath: Double = 0.40,
    val elbowTargetDeg: Double = 20.0,
    /** Elbow tasks: how far the shoulder may leave the range the task itself needs. */
    val shoulderDriftDeg: Double = 25.0,
    /** Shoulder tasks: allowed difference from the forward (90) or side (0) plane. */
    val planeDeg: Double = 35.0,
    val planeFromElevationDeg: Double = 40.0,
    /** Shoulder tasks: elbow bend that is compensation, judged above [compensationElevationDeg]. */
    val bentElbowDeg: Double = 40.0,
    val compensationElevationDeg: Double = 75.0,
    /** Resting at the start this long, with the movement unfinished, ends the attempt. */
    val returnDwellMs: Long = 600,
    /** More unmeasured time than this inside one attempt makes it unassessable. */
    val maxGapMs: Long = 1_000,
)

@Serializable
enum class Outcome(val label: String) {
    COMPLETE("Complete"),
    INCOMPLETE("Incomplete"),
    INCORRECT("Incorrect"),
    UNASSESSABLE("Unassessable"),
}

@Serializable
enum class Reason(val text: String) {
    ALL_CRITERIA_MET("All measurable criteria were met."),
    NOT_REACHED("A required position was not reached."),
    HOLD_SHORT("The position was not held long enough."),
    NOT_CONFIRMED("The physiotherapist's confirmation was not given."),
    ENDED_EARLY("The exercise was ended during this attempt."),
    TARGET_TIMEOUT("A game target was not reached in time."),
    OFF_PATH("The arm left the prescribed path."),
    OTHER_PATTERN("The movement started as the other diagonal pattern."),
    WRONG_SEQUENCE("The directions were done in the wrong order."),
    SHOULDER_MOVED("The shoulder moved instead of the elbow."),
    WRONG_PLANE("The arm lifted in a different direction from the one prescribed."),
    ELBOW_BENT("The elbow bent while the arm was lifting."),
    FOREARM_MISSING("The forearm sensor did not report."),
    MEASUREMENT_GAP("The measurement was interrupted."),
    HEADING_UNKNOWN("Calibrated without the forward pose: direction cannot be judged."),
}

@Serializable
data class Attempt(
    val index: Int,
    val set: Int,
    val outcome: Outcome,
    val reasons: List<Reason>,
    val startMs: Long,
    val endMs: Long,
    val minElbowDeg: Double? = null,
    val maxElbowDeg: Double? = null,
    val minElevationDeg: Double? = null,
    val maxElevationDeg: Double? = null,
    val longestHoldS: Double = 0.0,
    val loweringS: Double? = null,
    /** Replication: closest difference between the reproduced and the remembered arm direction. */
    val reproductionErrorDeg: Double? = null,
    val reproductionElbowErrorDeg: Double? = null,
    /** Long holds: largest wrist drift from where the hold began, arm lengths. */
    val driftArmLengths: Double? = null,
    val unmeasuredMs: Long = 0,
)

enum class Rule { PATH, ELBOW_TARGET, SHOULDER_STILL, PLANE, ELBOW_STRAIGHT, SEQUENCE }

data class Waypoint(
    val cue: String,
    val state: ArmState,
    val holdS: Double = 0.0,
    val confirm: String? = null,
    val hidden: Boolean = false,
    val prescribedHold: Boolean = false,
)

/** What an exercise requires, and what it cannot check. */
data class Profile(
    val key: String,
    val start: ArmState,
    val goals: List<Waypoint>,
    val rules: Set<Rule>,
    /** Start positions of patterns that must not be mistaken for this one. */
    val otherStarts: List<ArmState> = emptyList(),
    val targetRadius: Double? = null,
    /** 0 = abduction, 90 = forward; only with [Rule.PLANE]. */
    val planeDeg: Double? = null,
    /** Index of the first goal of the lowering phase. */
    val loweringFrom: Int? = null,
) {
    val needsHeading: Boolean get() = Rule.PLANE in rules || Rule.PATH in rules
}

/** One measured moment. A null [wrist] means the hand is not measured. */
data class Observation(
    val wrist: Vec3?,
    val upper: Vec3?,
    val elbowDeg: Double?,
)

private fun List<Double>.vector() = Vec3(this[0], this[1], this[2])

fun observation(
    sample: PoseSample,
    side: Side,
): Observation {
    val upper = sample.upper.vector()
    val forearm = sample.forearm?.vector()
    return Observation(
        wrist = forearm?.let { skeleton(upper, it, null, side).wrist },
        upper = upper,
        elbowDeg = forearm?.let { upper.angleTo(it).toDegrees() },
    )
}

private fun Vec3.elevationDeg() = angleTo(Vec3.DOWN).toDegrees()

private fun Vec3.planeDeg(side: Side) = atan2(y, side.sign * x).toDegrees()

fun between(
    from: ArmState,
    to: ArmState,
    f: Double,
) = ArmState(from.humerus.slerp(to.humerus, f), from.elbowDeg + (to.elbowDeg - from.elbowDeg) * f, 0.0)

enum class EvaluatorEvent { STEP_DONE, ATTEMPT_DONE }

class MovementEvaluator(
    val profile: Profile,
    val side: Side,
    private val headingMeasured: Boolean = true,
    private val prescribedHoldS: Double? = null,
    private val repsPerSet: Int = 0,
    /** True when an explicit action already started the first attempt's preparation. */
    armedAtStart: Boolean = false,
    private val tolerances: Tolerances = Tolerances(),
) {
    private class Active(
        val startMs: Long,
    ) {
        val violations = linkedSetOf<Reason>()
        var unmeasuredMs = 0L
        var forearmMissing = false
        var holdBroken = false
        var minElbow: Double? = null
        var maxElbow: Double? = null
        var minElevation: Double? = null
        var maxElevation: Double? = null
        var longestHold = 0.0
        var returnMs = 0L

        /** The hand has been away from the start since the last step was done. */
        var left = false
        var drift: Double? = null
        var loweringStartMs: Long? = null
        var reproductionError: Double? = null
        var reproductionElbow: Double? = null
    }

    private val finished = mutableListOf<Attempt>()
    val attempts: List<Attempt> get() = finished
    val completeCount: Int get() = finished.count { it.outcome == Outcome.COMPLETE }

    var goalIndex = 0
        private set
    var heldS = 0.0
        private set
    var awaitingConfirmation = false
        private set
    var armed = armedAtStart
        private set
    private var active: Active? = null
    private var otherArmedMs = 0L
    private var lastMs: Long? = null
    private var holdAnchor: Vec3? = null
    private var remembered: Pair<Vec3, Double?>? = null

    val isAttempting: Boolean get() = active != null
    val violation: Reason? get() = active?.violations?.firstOrNull()
    val goal: Waypoint get() = profile.goals[goalIndex]
    val holdNeededS: Double get() = holdNeeded(goal)

    private val startWrist = profile.start.skeleton(side).wrist
    private val startUpper = profile.start.skeleton(side).upperDir
    private val targets = profile.goals.map { it.state.skeleton(side) }
    private val radius = profile.targetRadius ?: tolerances.target
    private val waypoints = listOf(profile.start) + profile.goals.map { it.state }
    private val corridor: List<Vec3> =
        waypoints.zipWithNext().flatMap { (a, b) -> (0..24).map { between(a, b, it / 24.0).skeleton(side).wrist } }
    private val shoulderRange =
        waypoints.map { it.skeleton(side).upperDir.elevationDeg() }.let {
            (it.min() - tolerances.shoulderDriftDeg)..(it.max() + tolerances.shoulderDriftDeg)
        }

    private fun holdNeeded(goal: Waypoint) = prescribedHoldS?.takeIf { goal.prescribedHold && it > 0.0 } ?: goal.holdS

    private fun atStart(index: Int) = (targets[index].wrist - startWrist).length() <= radius

    /** A recorded or live sample. Repeated or out-of-order calls change nothing. */
    fun push(
        tMs: Long,
        sample: PoseSample,
    ): List<EvaluatorEvent> {
        val last = lastMs
        if (last != null && tMs <= last) return emptyList()
        val delta = if (last == null) 0L else tMs - last
        lastMs = tMs
        if (delta >= GAP_MS) {
            gap(delta)
            return observe(tMs, observation(sample, side), 0.0)
        }
        return observe(tMs, observation(sample, side), delta / 1000.0)
    }

    private fun gap(ms: Long) {
        heldS = 0.0
        holdAnchor = null
        otherArmedMs = 0L
        active?.let {
            it.unmeasuredMs += ms
            it.returnMs = 0L
        }
    }

    /** The exercise is paused: the time until the next sample is neither held nor a sensor gap. */
    fun pause() {
        heldS = 0.0
        holdAnchor = null
        lastMs = null
    }

    fun arm() {
        armed = true
    }

    fun observe(
        tMs: Long,
        o: Observation,
        dtS: Double,
    ): List<EvaluatorEvent> {
        val wrist = o.wrist
        if (wrist == null) return unmeasuredHand(tMs, o, dtS)
        val fromStart = (wrist - startWrist).length()
        var attempt = active
        if (attempt == null) {
            if (fromStart <= radius) armed = true
            val other =
                profile.otherStarts.any { (it.skeleton(side).wrist - wrist).length() <= radius }
            if (other) otherArmedMs += (dtS * 1000).toLong()
            val wrongPattern = !other && otherArmedMs >= tolerances.returnDwellMs && fromStart > tolerances.leave
            if ((armed && fromStart > tolerances.leave) || wrongPattern) {
                attempt = Active(tMs).also { active = it }
                if (wrongPattern) attempt.violations += Reason.OTHER_PATTERN
                otherArmedMs = 0L
            } else {
                // Phases that happen at the start position (taking hold) count before leaving it.
                return if (armed && atStart(goalIndex)) progress(tMs, o, dtS) else emptyList()
            }
        }
        if (fromStart > tolerances.leave) attempt.left = true
        measure(attempt, o)
        judge(attempt, o, wrist)
        val events = progress(tMs, o, dtS)
        val current = active ?: return events
        // Resting at the start between two steps is not giving up; coming back without reaching one is.
        if (current.left && fromStart <= radius && !atStart(goalIndex)) {
            current.returnMs += (dtS * 1000).toLong()
            if (current.returnMs >= tolerances.returnDwellMs) {
                finish(tMs, completed = false)
                return events + EvaluatorEvent.ATTEMPT_DONE
            }
        } else {
            current.returnMs = 0L
        }
        return events
    }

    private fun unmeasuredHand(
        tMs: Long,
        o: Observation,
        dtS: Double,
    ): List<EvaluatorEvent> {
        heldS = 0.0
        holdAnchor = null
        val upper = o.upper
        var attempt = active
        if (attempt == null) {
            // The upper arm alone can still show that something began; it cannot be judged.
            if (!armed || upper == null || upper.angleTo(startUpper).toDegrees() <= 25.0) return emptyList()
            attempt = Active(tMs).also { active = it }
        }
        attempt.unmeasuredMs += (dtS * 1000).toLong()
        attempt.forearmMissing = attempt.forearmMissing || upper != null
        if (upper != null && upper.angleTo(startUpper).toDegrees() <= 15.0) {
            attempt.returnMs += (dtS * 1000).toLong()
            if (attempt.returnMs >= tolerances.returnDwellMs) {
                finish(tMs, completed = false)
                return listOf(EvaluatorEvent.ATTEMPT_DONE)
            }
        }
        return emptyList()
    }

    private fun measure(
        a: Active,
        o: Observation,
    ) {
        o.elbowDeg?.let {
            a.minElbow = min(a.minElbow ?: it, it)
            a.maxElbow = max(a.maxElbow ?: it, it)
        }
        o.upper?.elevationDeg()?.let {
            a.minElevation = min(a.minElevation ?: it, it)
            a.maxElevation = max(a.maxElevation ?: it, it)
        }
    }

    private fun judge(
        a: Active,
        o: Observation,
        wrist: Vec3,
    ) {
        val rules = profile.rules
        val elevation = o.upper?.elevationDeg()
        if (Rule.SHOULDER_STILL in rules && elevation != null && elevation !in shoulderRange) a.violations += Reason.SHOULDER_MOVED
        if (Rule.PATH in rules && headingMeasured && corridor.minOf { (it - wrist).length() } > tolerances.offPath) {
            a.violations += Reason.OFF_PATH
        }
        val plane = profile.planeDeg
        if (Rule.PLANE in rules && headingMeasured && plane != null && elevation != null && elevation in tolerances.planeFromElevationDeg..150.0) {
            if (abs(o.upper.planeDeg(side) - plane) > tolerances.planeDeg) a.violations += Reason.WRONG_PLANE
        }
        if (Rule.ELBOW_STRAIGHT in rules && elevation != null && elevation > tolerances.compensationElevationDeg &&
            (o.elbowDeg ?: 0.0) > tolerances.bentElbowDeg
        ) {
            a.violations += Reason.ELBOW_BENT
        }
        if (Rule.SEQUENCE in rules) {
            val early =
                (goalIndex + 1 until profile.goals.size).any {
                    (targets[it].wrist - targets[goalIndex].wrist).length() > 2 * radius && (targets[it].wrist - wrist).length() <= radius
                }
            if (early) a.violations += Reason.WRONG_SEQUENCE
        }
    }

    private fun onGoal(o: Observation): Boolean {
        val wrist = o.wrist ?: return false
        if ((targets[goalIndex].wrist - wrist).length() > radius) return false
        val elbow = o.elbowDeg
        return !(Rule.ELBOW_TARGET in profile.rules && elbow != null && abs(elbow - goal.state.elbowDeg) > tolerances.elbowTargetDeg)
    }

    private fun progress(
        tMs: Long,
        o: Observation,
        dtS: Double,
    ): List<EvaluatorEvent> {
        val wrist = o.wrist ?: return emptyList()
        if (goal.hidden) reproduction(o)
        if (awaitingConfirmation) return emptyList()
        if (!onGoal(o)) {
            if (heldS > 0.0) active?.holdBroken = true
            heldS = 0.0
            holdAnchor = null
            return emptyList()
        }
        val anchor = holdAnchor ?: wrist.also { holdAnchor = it }
        heldS += dtS
        active?.let {
            it.longestHold = max(it.longestHold, heldS)
            if (holdNeeded(goal) >= 2.0) it.drift = max(it.drift ?: 0.0, (wrist - anchor).length())
        }
        if (heldS < holdNeeded(goal)) return emptyList()
        if (goal.confirm != null) {
            awaitingConfirmation = true
            return emptyList()
        }
        return advance(tMs, o)
    }

    private fun reproduction(o: Observation) {
        val a = active ?: return
        val (direction, elbow) = remembered ?: return
        val now = o.wrist?.normalized() ?: return
        val error = now.angleTo(direction).toDegrees()
        if (error < (a.reproductionError ?: Double.MAX_VALUE)) {
            a.reproductionError = error
            a.reproductionElbow = o.elbowDeg?.let { e -> elbow?.let { abs(e - it) } }
        }
    }

    fun confirm(tMs: Long): List<EvaluatorEvent> = if (awaitingConfirmation) advance(tMs, null) else emptyList()

    private fun advance(
        tMs: Long,
        o: Observation?,
    ): List<EvaluatorEvent> {
        // The position to be found again is where this patient actually held it.
        if (profile.goals.any { it.hidden } && goalIndex == 0) {
            o?.wrist?.normalized()?.let { remembered = it to o.elbowDeg }
        }
        awaitingConfirmation = false
        heldS = 0.0
        holdAnchor = null
        active?.left = false
        if (goalIndex < profile.goals.lastIndex) {
            goalIndex++
            if (goalIndex == profile.loweringFrom) active?.loweringStartMs = tMs
            return listOf(EvaluatorEvent.STEP_DONE)
        }
        if (active == null) active = Active(tMs)
        finish(tMs, completed = true)
        return listOf(EvaluatorEvent.STEP_DONE, EvaluatorEvent.ATTEMPT_DONE)
    }

    private fun finish(
        tMs: Long,
        completed: Boolean,
        extra: Reason? = null,
    ) {
        val a = active ?: return
        val reasons = a.violations.toMutableList()
        val gapped = a.unmeasuredMs >= tolerances.maxGapMs || (!completed && a.unmeasuredMs > 0) || a.forearmMissing && !completed
        val blind = !headingMeasured && profile.needsHeading
        val outcome =
            when {
                a.violations.isNotEmpty() -> Outcome.INCORRECT
                gapped -> Outcome.UNASSESSABLE
                !completed -> Outcome.INCOMPLETE
                blind -> Outcome.UNASSESSABLE
                else -> Outcome.COMPLETE
            }
        if (a.unmeasuredMs > 0) reasons += if (a.forearmMissing) Reason.FOREARM_MISSING else Reason.MEASUREMENT_GAP
        if (blind) reasons += Reason.HEADING_UNKNOWN
        if (!completed) {
            if (awaitingConfirmation && extra != null) reasons += Reason.NOT_CONFIRMED
            reasons +=
                extra ?: when {
                    awaitingConfirmation -> Reason.NOT_CONFIRMED
                    a.holdBroken -> Reason.HOLD_SHORT
                    else -> Reason.NOT_REACHED
                }
        }
        if (outcome == Outcome.COMPLETE) reasons += Reason.ALL_CRITERIA_MET
        val set = if (repsPerSet > 0) completeCount / repsPerSet + 1 else 1
        finished +=
            Attempt(
                index = finished.size + 1,
                set = set,
                outcome = outcome,
                reasons = reasons,
                startMs = a.startMs,
                endMs = tMs,
                minElbowDeg = a.minElbow,
                maxElbowDeg = a.maxElbow,
                minElevationDeg = a.minElevation,
                maxElevationDeg = a.maxElevation,
                longestHoldS = a.longestHold,
                loweringS = a.loweringStartMs?.takeIf { completed }?.let { (tMs - it) / 1000.0 },
                reproductionErrorDeg = a.reproductionError,
                reproductionElbowErrorDeg = a.reproductionElbow,
                driftArmLengths = a.drift,
                unmeasuredMs = a.unmeasuredMs,
            )
        active = null
        goalIndex = 0
        heldS = 0.0
        holdAnchor = null
        awaitingConfirmation = false
        remembered = null
        armed = false
    }

    /**
     * The exercise is over. An open attempt is left uncounted when it was stopped for pain (a
     * safety stop is not a failed attempt) or cut off by the app (its ending is unknown).
     */
    fun stop(
        tMs: Long,
        status: String,
    ) {
        if (status == SessionEnd.PAIN || status == SessionEnd.INTERRUPTED) {
            active = null
        } else {
            finish(tMs, completed = false, extra = Reason.ENDED_EARLY)
        }
    }
}

private fun joint(
    plane: Double,
    elevation: Double,
    elbow: Double,
    side: Side,
) = JointPose(plane, elevation, 0.0, elbow, 0.0).state(side)

/** Where each everyday task starts: (plane, elevation, elbow). */
private val TASK_STARTS: Map<String, Triple<Double, Double, Double>> =
    mapOf(
        Technique.T03.key to Triple(90.0, 30.0, 70.0),
        Technique.T04.key to Triple(90.0, 30.0, 70.0),
        Technique.T06.key to Triple(90.0, 35.0, 55.0),
        "task_elbow_flexion" to Triple(90.0, 30.0, 70.0),
        "task_elbow_extension" to Triple(90.0, 10.0, 110.0),
        "task_shoulder_abduction" to Triple(0.0, 12.0, 20.0),
        "task_pnf_d1_extension" to Triple(135.0, 120.0, 30.0),
        "task_pnf_d2_extension" to Triple(30.0, 130.0, 10.0),
    )
private val LAP = Triple(90.0, 15.0, 75.0)

fun taskProfile(
    task: FunctionalTask,
    side: Side,
): Profile {
    val start = TASK_STARTS[task.key] ?: LAP
    val rules =
        when (task.key) {
            "task_elbow_flexion", "task_elbow_extension" -> setOf(Rule.PATH, Rule.ELBOW_TARGET, Rule.SHOULDER_STILL)
            "task_shoulder_flexion", "task_shoulder_abduction" -> setOf(Rule.PATH, Rule.PLANE, Rule.ELBOW_STRAIGHT)
            Technique.T06.key -> setOf(Rule.PATH, Rule.SEQUENCE)
            else -> setOf(Rule.PATH)
        }
    return Profile(
        key = task.key,
        start = joint(start.first, start.second, start.third, side),
        goals = task.steps.map { Waypoint(it.cue, it.pose.state(side), it.holdS, it.confirm, it.hidden, it.prescribedHold) },
        rules = rules,
        planeDeg =
        when (task.key) {
            "task_shoulder_flexion" -> 90.0
            "task_shoulder_abduction" -> 0.0
            else -> null
        },
        loweringFrom = if (task.key == Technique.T04.key) 3 else null,
    )
}

/** D1 or D2 flexion along the games' own reference path, through thirds of it in order. */
fun pathProfile(
    config: PnfConfig,
    key: String,
): Profile {
    val cfg = config.sanitized()

    fun at(
        c: PnfConfig,
        u: Double,
    ) = c.referenceState(u, false)
    val other = if (cfg.pattern == PnfPattern.D1_FLEXION) PnfPattern.D2_FLEXION else PnfPattern.D1_FLEXION
    return Profile(
        key = key,
        start = at(cfg, 0.0),
        goals =
        listOf(
            Waypoint("Move up and across", at(cfg, 1.0 / 3)),
            Waypoint("Keep going", at(cfg, 2.0 / 3)),
            Waypoint("Reach the top", at(cfg, 1.0)),
        ),
        rules = setOf(Rule.PATH),
        otherStarts = listOf(at(cfg.copy(pattern = other), 0.0)),
        targetRadius = cfg.tolerance,
    )
}

/** The evaluation profile of [exerciseKey], or null when the exercise has no repetitions to judge. */
fun profileFor(
    exerciseKey: String,
    side: Side,
    reach: Double = PnfConfig(PnfPattern.D1_FLEXION, side).reach,
): Profile? = when (exerciseKey) {
    "pnf_d1" -> pathProfile(PnfConfig(PnfPattern.D1_FLEXION, side, reach = reach), exerciseKey)
    "pnf_d2" -> pathProfile(PnfConfig(PnfPattern.D2_FLEXION, side, reach = reach), exerciseKey)
    else -> FunctionalTasks.byKey(exerciseKey)?.let { taskProfile(it, side) }
}

/** The evaluation kept beside a recording; the recording's own file is unchanged. */
@Serializable
data class SessionEvaluation(
    val version: Int = PROFILE_VERSION,
    val sessionId: String,
    val patientId: String,
    val exerciseKey: String,
    val title: String,
    val planId: String?,
    val planVersion: Int?,
    val side: String,
    val startedAt: String,
    /** "sample" (preloaded) or "user" (done on this phone). */
    val origin: String,
    val source: String,
    val sets: Int,
    val reps: Int,
    val status: String,
    val attempts: List<Attempt>,
) {
    val prescribed: Int get() = sets * reps
    fun count(outcome: Outcome) = attempts.count { it.outcome == outcome }
    val complete: Int get() = count(Outcome.COMPLETE)
    val remaining: Int get() = (prescribed - complete).coerceAtLeast(0)
    val isSample: Boolean get() = origin == SAMPLE

    companion object {
        const val SAMPLE = "sample"
        const val USER = "user"
    }
}

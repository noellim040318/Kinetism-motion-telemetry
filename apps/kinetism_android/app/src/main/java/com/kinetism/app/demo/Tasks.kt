package com.kinetism.app.demo

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.JointPose
import com.kinetism.domain.math.Vec3

/*
 * The everyday-task activities: one engine, many tasks. A task is a list of wrist positions to
 * reach (and sometimes hold); positions come from joint poses, so every one of them is a place
 * the arm can be. Facilitation, resistance, contraction and relaxation are never inferred from
 * the sensors: those steps wait for the physiotherapist's confirmation.
 */

enum class Prop { CLOTH, DRAWER, PARCEL, CUP, DIAL, IRON, TRAY, LANTERN, BLIND, SPOON, BALL }

data class TaskStep(
    val cue: String,
    val pose: JointPose,
    /** Seconds the position must be kept, counted on measured time only. */
    val holdS: Double = 0.3,
    /** What the physiotherapist has to confirm before the step counts; null: the position is enough. */
    val confirm: String? = null,
    /** The target is not drawn: the patient finds it from memory (replication). */
    val hidden: Boolean = false,
    /** The hold uses the prescribed holding time. */
    val prescribedHold: Boolean = false,
) {
    fun target(side: Side): Vec3 = pose.state(side).skeleton(side).wrist
}

data class FunctionalTask(
    val key: String,
    val title: String,
    val activity: String,
    val prop: Prop,
    val steps: List<TaskStep>,
    val supervised: Boolean = false,
) {
    val needsConfirmation: Boolean get() = steps.any { it.confirm != null }
}

private fun pose(
    plane: Double,
    elevation: Double,
    elbow: Double,
) = JointPose(planeDeg = plane, elevationDeg = elevation, axialDeg = 0.0, elbowDeg = elbow, pronationDeg = 0.0)

object FunctionalTasks {
    private val lap = pose(90.0, 15.0, 75.0)
    private val table = pose(90.0, 30.0, 70.0)

    val all: List<FunctionalTask> =
        listOf(
            FunctionalTask(
                Technique.T01.key,
                "Clean the window",
                "Wipe from side to side, first with your physiotherapist guiding, then on your own.",
                Prop.CLOTH,
                listOf(
                    TaskStep("Bring the cloth to the window", pose(80.0, 70.0, 50.0), confirm = "I guided the start of the movement"),
                    TaskStep("Wipe outwards", pose(40.0, 75.0, 40.0)),
                    TaskStep("Wipe back in", pose(105.0, 70.0, 45.0)),
                    TaskStep("Lower the cloth", lap, confirm = "Ready for the next stroke"),
                ),
            ),
            FunctionalTask(
                Technique.T02.key,
                "Open the drawer",
                "Reach to the handle, pull the drawer open, push it closed.",
                Prop.DRAWER,
                listOf(
                    TaskStep("Reach to the handle", pose(90.0, 65.0, 20.0), confirm = "Start cue given"),
                    TaskStep("Pull the drawer open", pose(90.0, 10.0, 100.0)),
                    TaskStep("Push it closed", pose(90.0, 65.0, 20.0)),
                ),
            ),
            FunctionalTask(
                Technique.T03.key,
                "Parcel to the shelves",
                "Lift the parcel past each shelf, pausing at every one, then bring it down.",
                Prop.PARCEL,
                listOf(
                    TaskStep("Pick up the parcel", table),
                    TaskStep("Low shelf", pose(90.0, 45.0, 55.0), holdS = 1.0, confirm = "Cue given at the low shelf"),
                    TaskStep("Middle shelf", pose(90.0, 70.0, 40.0), holdS = 1.0, confirm = "Cue given at the middle shelf"),
                    TaskStep("Top shelf", pose(90.0, 100.0, 30.0), holdS = 1.0),
                    TaskStep("Bring it back down", table),
                ),
            ),
            FunctionalTask(
                Technique.T04.key,
                "Lift the cup",
                "Lift the cup, keep it still, then lower it slowly without letting go of control.",
                Prop.CUP,
                listOf(
                    TaskStep("Take hold of the cup", table, holdS = 0.5),
                    TaskStep("Lift it to your mouth", pose(90.0, 40.0, 125.0)),
                    TaskStep("Keep it still", pose(90.0, 40.0, 125.0), holdS = 3.0, prescribedHold = true),
                    TaskStep("Lower it slowly: half way", pose(90.0, 35.0, 100.0), holdS = 0.6),
                    TaskStep("Put it on the table", table, holdS = 0.5),
                ),
            ),
            FunctionalTask(
                Technique.T05.key,
                "Set the dial",
                "Feel the position, return to rest, then find the same position again.",
                Prop.DIAL,
                listOf(
                    TaskStep("Move to the dial and remember it", pose(75.0, 60.0, 60.0), holdS = 3.0),
                    TaskStep("Back to your lap", lap),
                    TaskStep("Find the dial position again", pose(75.0, 60.0, 60.0), holdS = 1.5, hidden = true),
                    TaskStep("Back to your lap", lap),
                ),
            ),
            FunctionalTask(
                Technique.T06.key,
                "Iron the shirt",
                "Push the iron away and pull it back, changing direction without stopping.",
                Prop.IRON,
                listOf(
                    TaskStep("Push the iron away", pose(90.0, 70.0, 15.0), holdS = 0.0),
                    TaskStep("Pull it back", pose(90.0, 10.0, 110.0), holdS = 0.0),
                ),
            ),
            FunctionalTask(
                Technique.T07.key,
                "Hold the tray",
                "Keep the tray level and still while your physiotherapist gives gentle pushes.",
                Prop.TRAY,
                listOf(
                    TaskStep("Bring the tray up", pose(90.0, 45.0, 80.0)),
                    TaskStep("Keep it still", pose(90.0, 45.0, 80.0), holdS = 8.0, prescribedHold = true, confirm = "I applied the stabilising cues"),
                    TaskStep("Put it down", lap),
                ),
                supervised = true,
            ),
            FunctionalTask(
                Technique.T08.key,
                "Hold the lantern",
                "Raise the lantern to a comfortable limit, hold, relax, then go a little further.",
                Prop.LANTERN,
                listOf(
                    TaskStep("Raise to your comfortable limit", pose(60.0, 80.0, 25.0)),
                    TaskStep("Hold without moving", pose(60.0, 80.0, 25.0), holdS = 5.0, prescribedHold = true, confirm = "Hold performed"),
                    TaskStep("Let go of the effort", pose(60.0, 80.0, 25.0), holdS = 3.0, confirm = "Patient relaxed"),
                    TaskStep("A little higher, if comfortable", pose(60.0, 95.0, 25.0), confirm = "New range is comfortable"),
                    TaskStep("Lower the lantern", lap),
                ),
                supervised = true,
            ),
            FunctionalTask(
                Technique.T09.key,
                "Work the blind",
                "Draw the blind cord down, work against your physiotherapist, relax, then reach higher.",
                Prop.BLIND,
                listOf(
                    TaskStep("Reach up to the cord", pose(90.0, 95.0, 30.0)),
                    TaskStep("Pull against your physiotherapist", pose(90.0, 80.0, 45.0), confirm = "Contraction performed"),
                    TaskStep("Relax", pose(90.0, 80.0, 45.0), holdS = 3.0, confirm = "Patient relaxed"),
                    TaskStep("Reach a little higher", pose(90.0, 115.0, 20.0), confirm = "New range is comfortable"),
                    TaskStep("Arm down", lap),
                ),
                supervised = true,
            ),
            FunctionalTask(
                "task_elbow_flexion",
                "Spoon to mouth",
                "Bend your elbow to bring the spoon to your mouth.",
                Prop.SPOON,
                listOf(TaskStep("Bend your elbow", pose(90.0, 20.0, 130.0), holdS = 1.0), TaskStep("Back to the table", table)),
            ),
            FunctionalTask(
                "task_elbow_extension",
                "Push the glass away",
                "Straighten your elbow to slide the glass across the table.",
                Prop.CUP,
                listOf(TaskStep("Straighten your elbow", pose(90.0, 55.0, 5.0), holdS = 1.0), TaskStep("Bring it back", pose(90.0, 10.0, 110.0))),
            ),
            FunctionalTask(
                "task_shoulder_flexion",
                "Book to the shelf",
                "Lift your arm forward to the shelf and bring it down.",
                Prop.PARCEL,
                listOf(TaskStep("Lift forward to the shelf", pose(90.0, 100.0, 15.0), holdS = 1.0), TaskStep("Arm down", lap)),
            ),
            FunctionalTask(
                "task_shoulder_abduction",
                "Switch on the side lamp",
                "Lift your arm out to the side to the switch.",
                Prop.DIAL,
                listOf(TaskStep("Lift out to the side", pose(5.0, 85.0, 10.0), holdS = 1.0), TaskStep("Arm down", pose(0.0, 12.0, 20.0))),
            ),
            FunctionalTask(
                "task_pnf_d1_extension",
                "D1 extension: toss to the basket",
                "From beside the opposite ear, take the ball down and out past your hip.",
                Prop.BALL,
                listOf(TaskStep("Start by the opposite ear", pose(135.0, 120.0, 30.0)), TaskStep("Down and out past your hip", pose(-10.0, 30.0, 5.0))),
            ),
            FunctionalTask(
                "task_pnf_d2_extension",
                "D2 extension: sheathe the sword",
                "From high and out to the side, take your hand down to the opposite hip.",
                Prop.IRON,
                listOf(TaskStep("Start high, out to the side", pose(30.0, 130.0, 10.0)), TaskStep("Down to the opposite hip", pose(130.0, 25.0, 20.0))),
            ),
        )

    fun byKey(key: String): FunctionalTask? = all.firstOrNull { it.key == key }

    fun forMovement(movement: AssessedMovement): FunctionalTask? = byKey("task_${movement.key}")
}

/** How close (arm lengths) the measured wrist has to be to a target. */
const val TARGET_RADIUS: Double = 0.16

enum class TaskEvent { STEP_DONE, REP_DONE, FINISHED }

/**
 * One run of a [task] from wrist positions alone: the step view of [MovementEvaluator], which
 * does all the matching and counting. [update] takes the measured wrist, or null when it is
 * not measured: then nothing is reached and no time counts.
 */
class TaskRun(
    val task: FunctionalTask,
    val side: Side,
    val reps: Int,
    prescribedHoldS: Double? = null,
    private val restS: Double = 0.0,
) {
    private val evaluator = MovementEvaluator(taskProfile(task, side), side, prescribedHoldS = prescribedHoldS, armedAtStart = true)
    private var elapsedMs = 0L

    var restLeftS = 0.0
        private set

    val repsDone: Int get() = evaluator.completeCount
    val stepIndex: Int get() = evaluator.goalIndex
    val heldS: Double get() = evaluator.heldS
    val awaitingConfirmation: Boolean get() = evaluator.awaitingConfirmation
    val finished: Boolean get() = repsDone >= reps
    val step: TaskStep get() = task.steps[stepIndex]
    val holdNeededS: Double get() = evaluator.holdNeededS

    fun update(
        wrist: Vec3?,
        dtS: Double,
    ): List<TaskEvent> {
        if (finished) return emptyList()
        if (restLeftS > 0.0) {
            restLeftS = (restLeftS - dtS).coerceAtLeast(0.0)
            return emptyList()
        }
        elapsedMs += (dtS * 1000).toLong()
        val before = repsDone
        return events(evaluator.observe(elapsedMs, Observation(wrist, null, null), dtS), before)
    }

    /** The physiotherapist's confirmation; ignored unless a reached step is waiting for it. */
    fun confirm(): List<TaskEvent> {
        val before = repsDone
        return events(evaluator.confirm(elapsedMs), before)
    }

    private fun events(
        from: List<EvaluatorEvent>,
        before: Int,
    ): List<TaskEvent> {
        if (EvaluatorEvent.ATTEMPT_DONE in from) evaluator.arm()
        val result = mutableListOf<TaskEvent>()
        if (EvaluatorEvent.STEP_DONE in from) result += TaskEvent.STEP_DONE
        if (repsDone > before) {
            result += TaskEvent.REP_DONE
            if (finished) result += TaskEvent.FINISHED else restLeftS = restS
        }
        return result
    }
}

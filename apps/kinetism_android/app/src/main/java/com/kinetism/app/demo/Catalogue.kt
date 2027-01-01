package com.kinetism.app.demo

/*
 * The local demonstration catalogue and its transparent recommendation rules. T01-T09 are
 * demonstration aliases of the shared identifiers below. The rules only match what the
 * physiotherapist entered: no grade thresholds, no dosage, no trained model.
 */

enum class Technique(
    val code: String,
    val key: String,
    val title: String,
) {
    T01("T01", "technique_rhythmic_initiation", "Rhythmic initiation"),
    T02("T02", "technique_repeated_contractions_beginning", "Repeated contractions from beginning"),
    T03("T03", "technique_repeated_contractions_range", "Repeated contractions throughout range"),
    T04("T04", "technique_combination_of_isotonics", "Combination of isotonics"),
    T05("T05", "technique_replication", "Replication"),
    T06("T06", "technique_reversals", "Reversals"),
    T07("T07", "technique_rhythmic_stabilization", "Rhythmic stabilization"),
    T08("T08", "technique_hold_relax", "Hold-relax"),
    T09("T09", "technique_contract_relax", "Contract-relax"),
}

/** Kept open on purpose: the supplied catalogue does not say whether this is T08, T09 or separate. */
const val UNRESOLVED_TERM: String =
    "\"Contract-Hold Relax\" is not mapped to any exercise. Its meaning needs a clinician's decision."

enum class Goal(
    val label: String,
    val techniques: List<Technique>,
) {
    MOTION_INITIATION("Motion initiation", listOf(Technique.T01, Technique.T02)),
    LEARNING_MOTION("Learning a motion", listOf(Technique.T01, Technique.T02, Technique.T03, Technique.T04, Technique.T05)),
    CHANGING_SPEED("Changing movement speed", listOf(Technique.T01, Technique.T02, Technique.T03, Technique.T06)),
    STRENGTH("Increasing strength", listOf(Technique.T02, Technique.T03, Technique.T04, Technique.T06, Technique.T07)),
    STABILITY("Increasing stability", listOf(Technique.T04, Technique.T06, Technique.T07)),
    COORDINATION(
        "Coordination and control",
        listOf(Technique.T01, Technique.T02, Technique.T03, Technique.T04, Technique.T05, Technique.T06, Technique.T07),
    ),
    ENDURANCE("Endurance", listOf(Technique.T02, Technique.T03, Technique.T06, Technique.T07)),
    RANGE_OF_MOTION("Range of motion", listOf(Technique.T02, Technique.T03, Technique.T06, Technique.T07, Technique.T08, Technique.T09)),
    RELAXATION("Relaxation", listOf(Technique.T01, Technique.T07, Technique.T08)),
    PAIN_REDUCTION("Pain reduction", listOf(Technique.T06, Technique.T07, Technique.T08)),
}

/** A structured finding, and the objective with the same subject. */
enum class Impairment(
    val label: String,
    val goal: Goal,
) {
    INITIATION("Difficulty starting movement", Goal.MOTION_INITIATION),
    MOTOR_LEARNING("Difficulty learning the movement", Goal.LEARNING_MOTION),
    SPEED("Cannot vary movement speed", Goal.CHANGING_SPEED),
    WEAKNESS("Weakness", Goal.STRENGTH),
    INSTABILITY("Instability", Goal.STABILITY),
    COORDINATION("Poor coordination or control", Goal.COORDINATION),
    FATIGUE("Low endurance", Goal.ENDURANCE),
    LIMITED_RANGE("Limited range of motion", Goal.RANGE_OF_MOTION),
    TENSION("Muscle tension", Goal.RELAXATION),
    PAIN("Pain", Goal.PAIN_REDUCTION),
}

/** The movements a physiotherapist grades in the demo. */
enum class AssessedMovement(
    val key: String,
    val label: String,
) {
    SHOULDER_ABDUCTION("shoulder_abduction", "Shoulder abduction"),
    SHOULDER_FLEXION("shoulder_flexion", "Shoulder flexion"),
    ELBOW_FLEXION("elbow_flexion", "Elbow flexion"),
    ELBOW_EXTENSION("elbow_extension", "Elbow extension"),
}

/** The grades offered; "not assessed" is the absence of one, and nothing is ever preselected. */
val CLINICIAN_GRADES: List<String> = listOf("0", "1", "2-", "2", "2+", "3-", "3", "3+", "4-", "4", "4+", "5")

data class Candidate(
    val exerciseKey: String,
    val title: String,
    val reasons: List<String>,
)

/**
 * Candidates for what was entered, each with why it is listed. Techniques come from the chosen
 * objectives and from each impairment's objective; a movement activity is listed for each
 * movement the physiotherapist graded. Nothing is selected for them.
 */
fun recommend(
    grades: Map<String, String>,
    impairments: Set<Impairment>,
    goals: Set<Goal>,
): List<Candidate> {
    val reasons = linkedMapOf<Technique, MutableList<String>>()
    for (goal in Goal.entries) {
        val from = impairments.filter { it.goal == goal }.map { "Impairment \"${it.label}\" → ${goal.label}" }
        val why = (if (goal in goals) listOf("Objective: ${goal.label}") else emptyList()) + from
        if (why.isEmpty()) continue
        for (technique in goal.techniques) reasons.getOrPut(technique) { mutableListOf() }.addAll(why)
    }
    val techniques =
        reasons.entries.sortedBy { it.key.ordinal }.map { (t, why) -> Candidate(t.key, "${t.code} ${t.title}", why) }
    val movements =
        AssessedMovement.entries.mapNotNull { movement ->
            val grade = grades[movement.key] ?: return@mapNotNull null
            val task = FunctionalTasks.forMovement(movement) ?: return@mapNotNull null
            Candidate(task.key, task.title, listOf("You graded ${movement.label.lowercase()} $grade"))
        }
    return techniques + movements
}

package com.kinetism.app.ui.patient

import com.kinetism.app.demo.FunctionalTasks
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.GradeModifier
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.clinical.allowsModifier
import com.kinetism.domain.clinical.exerciseLevel
import com.kinetism.domain.clinical.formatGrade
import com.kinetism.domain.clinical.suggestItems
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.plans.Plan
import com.kinetism.domain.plans.PlanItem
import com.kinetism.domain.plans.PlanStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * Pure rules behind the patient's home and plan screens (desktop `welcome.rs`, `hub.rs`,
 * `caregiver.rs`, `results.rs` and `game::streak_days`). The confirmed grade, the
 * provisional estimate and the exercise level are kept apart everywhere.
 */

// ---- Plans

fun PlanItemRow.toPlanItem(): PlanItem? {
    val itemId = id ?: return null
    return PlanItem(
        id = itemId,
        exerciseKey = exerciseKey,
        exerciseLevel = exerciseLevel,
        assistanceMode = assistanceMode,
        reps = prescribedReps,
        caregiverRequired = caregiverRequired,
        caregiverInstructions = caregiverInstructions.orEmpty(),
        resistanceNote = resistanceNote.orEmpty(),
    )
}

/** `null` for a status this app does not know. */
fun PlanRow.toPlan(): Plan? {
    val planStatus = PlanStatus.fromKey(status) ?: return null
    return Plan(
        id = id,
        patientId = patientId,
        version = version,
        status = planStatus,
        rationale = rationale.orEmpty(),
        decisionNotes = decisionNotes.orEmpty(),
        decidedAt = Timestamps.parse(decidedAt),
        validUntil = Timestamps.parse(validUntil),
        createdAt = Timestamps.parse(createdAt),
        items = items.mapNotNull { it.toPlanItem() },
    )
}

/**
 * The plans the patient sees, newest first. A plan whose items did not upload can never be
 * approved, so it is not shown (desktop rule).
 */
fun visiblePlans(rows: List<PlanRow>): List<Plan> = rows
    .mapNotNull { it.toPlan() }
    .filter { it.items.isNotEmpty() }
    .sortedWith(compareByDescending<Plan> { it.createdAt ?: Instant.EPOCH }.thenByDescending { it.version })

/** The patient's plans sorted for display. */
data class PatientPlans(
    /** All visible plans, newest first. */
    val all: List<Plan>,
    /** The approved, unexpired plan: the only one whose items can be played. */
    val current: Plan?,
    /** Plans waiting for a physiotherapist decision. */
    val pending: List<Plan>,
    /** The newest plan when the physiotherapist asked for changes or rejected it. */
    val declined: Plan?,
    /** Everything else (expired, superseded, older decisions). */
    val history: List<Plan>,
) {
    val latest: Plan? get() = all.firstOrNull()
}

fun patientPlans(
    rows: List<PlanRow>,
    now: Instant,
): PatientPlans {
    val plans = visiblePlans(rows)
    val current = plans.firstOrNull { it.isPlayable(now) }
    val pending = plans.filter { it.effectiveStatus(now) == PlanStatus.PENDING }
    val declined =
        plans.firstOrNull()?.takeIf {
            val status = it.effectiveStatus(now)
            status == PlanStatus.CHANGES_REQUESTED || status == PlanStatus.REJECTED
        }
    val history = plans.filter { it != current && it !in pending && it != declined }
    return PatientPlans(plans, current, pending, declined, history)
}

/**
 * A new plan may be asked for only while the patient has neither a plan waiting for approval
 * nor an approved, unexpired one (desktop approval screen).
 */
fun canProposePlan(plans: PatientPlans): Boolean = plans.current == null && plans.pending.isEmpty()

/** What the home screen says about the plan when nothing can be played. */
sealed interface PlanState {
    data class Playable(
        val plan: Plan,
    ) : PlanState

    data object NoPlan : PlanState

    data class Pending(
        val plan: Plan,
    ) : PlanState

    data class Declined(
        val plan: Plan,
        val status: PlanStatus,
    ) : PlanState

    data class Ended(
        val plan: Plan,
    ) : PlanState
}

fun planState(
    plans: PatientPlans,
    now: Instant,
): PlanState {
    plans.current?.let { return PlanState.Playable(it) }
    val latest = plans.latest ?: return PlanState.NoPlan
    return when (val status = latest.effectiveStatus(now)) {
        PlanStatus.PENDING -> PlanState.Pending(latest)
        PlanStatus.CHANGES_REQUESTED, PlanStatus.REJECTED -> PlanState.Declined(latest, status)
        PlanStatus.EXPIRED, PlanStatus.APPROVED -> PlanState.Ended(latest)
    }
}

/** Heading and body text for a plan that cannot be played (desktop wording where it exists). */
fun planStateText(state: PlanState): Pair<String, String> = when (state) {
    is PlanState.Playable -> {
        "Today's exercises" to "Your plan for today."
    }

    PlanState.NoPlan -> {
        "Do an assessment first" to
            "Check your arm below. A plan is suggested from the result and sent to your physiotherapist for approval."
    }

    is PlanState.Pending -> {
        "Waiting for Physiotherapist Approval" to
            "You cannot start these exercises until your physiotherapist approves them."
    }

    is PlanState.Declined -> {
        val note = state.plan.decisionNotes.ifBlank { null }?.let { "Physiotherapist note: $it" } ?: "No note was added."
        val heading =
            if (state.status == PlanStatus.REJECTED) {
                "Your physiotherapist did not approve the plan"
            } else {
                "Your physiotherapist asked for changes"
            }
        heading to "$note You can send a new plan from Exercises."
    }

    // No end date: the plan has ended, and that is all the patient needs.
    is PlanState.Ended -> {
        "Your exercise plan has ended" to "Ask your physiotherapist for a new plan from Exercises."
    }
}

/** The rationale sent with a rule-based plan suggestion (desktop wording). */
fun planRationale(level: Int): String = "Rule-based suggestion for exercise level $level"

/** Today's line about a newer plan the physiotherapist declined, with their note (no plan version: the patient never sees one). */
fun declinedPlanLine(plan: Plan): String {
    val note = plan.decisionNotes.ifBlank { null }?.let { ": $it" }.orEmpty()
    val verb = if (plan.status == PlanStatus.REJECTED) "did not approve" else "asked for changes to"
    return "Your physiotherapist $verb your new plan$note"
}

/** The suggested exercises as plan rows (desktop `item_row`): empty instructions are not sent. */
fun suggestedPlanItems(level: Int): List<PlanItemRow> = suggestItems(level).map {
    PlanItemRow(
        exerciseKey = it.exerciseKey,
        exerciseLevel = it.exerciseLevel.coerceIn(1, 4),
        assistanceMode = it.assistanceMode,
        prescribedReps = it.reps,
        caregiverRequired = it.caregiverRequired,
        caregiverInstructions = it.caregiverInstructions.ifEmpty { null },
    )
}

// ---- Exercises

/**
 * Exercise title: the game's title when the app has a game for [key], else the key in
 * words. The game's "Level N - " prefix is dropped: it is the game's level, not the
 * plan's exercise level, and showing both confuses (same rule as the physio screens).
 */
fun exerciseTitle(key: String): String = FunctionalTasks.byKey(key)?.title ?: GameLevel
    .fromKey(key)
    ?.title
    ?.substringAfter(" - ")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
    ?: humanize(key)

/** `functional_reach` -> "Functional reach". */
fun humanize(key: String): String = key
    .split('_', '-', ' ')
    .filter { it.isNotBlank() }
    .joinToString(" ")
    .lowercase(Locale.ROOT)
    .replaceFirstChar { it.titlecase(Locale.ROOT) }
    .ifEmpty { "Exercise" }

/** Assistance mode in words (desktop `mode_name`). */
fun modeLabel(mode: String): String = when (mode) {
    "passive" -> "Passive (caregiver moves the arm)"
    "active_assisted" -> "Active-assisted"
    "active" -> "Active"
    "supervised_resistance" -> "Therapist-supervised resistance"
    else -> "Unspecified"
}

/** General safety steps for the person helping, per assistance mode (desktop `mode_guidance`). */
data class CaregiverGuidance(
    val heading: String,
    val steps: List<String>,
)

fun caregiverGuidance(mode: String): CaregiverGuidance = when (mode) {
    "passive" -> {
        CaregiverGuidance(
            "PASSIVE",
            listOf(
                "The caregiver moves the arm. The patient does not need to push.",
                "Move slowly and smoothly, within the range that is comfortable.",
                "Support the arm at the elbow and wrist the whole time.",
                "Stop at once if the patient reports pain or you feel the arm resist.",
            ),
        )
    }

    "active_assisted" -> {
        CaregiverGuidance(
            "ACTIVE-ASSISTED",
            listOf(
                "The patient starts the movement. The caregiver helps only as much as needed.",
                "Support the weight of the arm and guide the path.",
                "Let the patient do as much as they can. Do not force the last part of the range.",
                "Stop at once if the patient reports pain.",
            ),
        )
    }

    "active" -> {
        CaregiverGuidance(
            "ACTIVE",
            listOf(
                "The patient moves the arm alone. The caregiver stays nearby.",
                "Check that the patient is seated upright and comfortable.",
                "Stop the exercise if the patient reports pain or becomes tired.",
            ),
        )
    }

    "supervised_resistance" -> {
        CaregiverGuidance(
            "THERAPIST-SUPERVISED RESISTANCE",
            listOf(
                "Only do this with the physiotherapist present.",
                "The physiotherapist decides and applies any resistance. Do not add resistance yourself.",
                "Stop at once if the patient reports pain.",
            ),
        )
    }

    else -> {
        CaregiverGuidance("UNSPECIFIED", listOf("Ask your physiotherapist how to help."))
    }
}

/** One exercise of the approved plan as the patient's home shows it (desktop `PlanLine`). */
data class ExerciseLine(
    val item: PlanItem,
    val title: String,
    val modeLabel: String,
    val doneToday: Boolean,
    /** Best score (0-100) ever reached on this exercise, if played. */
    val bestScore: Double?,
    /** The app has a game for this exercise key. */
    val hasGame: Boolean,
)

/**
 * The plan's exercises with the patient's best score on each and whether it was played today.
 * Rounds count for the exercise key, as on the desktop (a new plan version keeps the history).
 */
fun exerciseLines(
    plan: Plan,
    sessions: List<GameSessionRow>,
    today: LocalDate,
    zone: ZoneId,
): List<ExerciseLine> = plan.items.map { item ->
    val rounds = sessions.filter { it.exerciseKey == item.exerciseKey }
    ExerciseLine(
        item = item,
        title = exerciseTitle(item.exerciseKey),
        modeLabel = modeLabel(item.assistanceMode),
        doneToday = rounds.any { localDay(it.recordedAt, zone) == today },
        bestScore = rounds.mapNotNull { it.gameScore }.maxOrNull(),
        hasGame = GameLevel.fromKey(item.exerciseKey) != null || FunctionalTasks.byKey(item.exerciseKey) != null,
    )
}

private fun localDay(
    timestamp: String,
    zone: ZoneId,
): LocalDate? = Timestamps.parse(timestamp)?.atZone(zone)?.toLocalDate()

/** What an MMT grade means, in a few plain words (the live MMT estimate, the Strength row). */
fun gradeMeaning(grade: Int): String = when (grade.coerceIn(0, 5)) {
    0 -> "No movement yet"
    1 -> "A flicker of movement"
    2 -> "With gravity removed"
    3 -> "Against gravity"
    4 -> "Against some resistance"
    else -> "Against full resistance"
}

// ---- Grades

/** Assessments of [movement] (on [side], when given), newest first. */
fun assessmentsOf(
    assessments: List<MmtAssessmentRow>,
    movement: Movement,
    side: Side?,
): List<MmtAssessmentRow> = assessments
    .filter { it.movement == movement.key && (side == null || it.side == side.key) }
    .sortedByDescending { Timestamps.parse(it.assessedAt) ?: Instant.EPOCH }

/** The grades of one movement, never merged: confirmed by the physiotherapist vs provisional. */
data class MovementGrades(
    val movement: Movement,
    /** Newest assessment a physiotherapist confirmed. */
    val confirmed: MmtAssessmentRow?,
    /** The newest attempt, while it still waits for the physiotherapist (automatic estimate). */
    val provisional: MmtAssessmentRow?,
) {
    val confirmedLabel: String? get() = confirmed?.let(::confirmedGradeLabel)
}

fun movementGrades(
    assessments: List<MmtAssessmentRow>,
    movement: Movement,
    side: Side?,
): MovementGrades {
    val list = assessmentsOf(assessments, movement, side)
    return MovementGrades(
        movement = movement,
        confirmed = list.firstOrNull { it.isConfirmed && it.clinicalGrade != null },
        provisional = list.firstOrNull()?.takeIf { !it.isConfirmed && it.provisionalGrade != null },
    )
}

/** "3+", "2-" or "4" for a confirmed assessment; "–" when it has no clinical grade. */
fun confirmedGradeLabel(row: MmtAssessmentRow): String {
    val grade = row.clinicalGrade ?: return "–"
    return formatGrade(grade, row.clinicalModifier?.let(GradeModifier::fromKey))
}

/** A confirmed grade on a scale that also orders the + and - modifiers (desktop `rank`). */
internal fun rank(
    grade: Int,
    modifier: GradeModifier?,
): Int {
    val step =
        when {
            modifier == GradeModifier.PLUS && allowsModifier(grade) -> 1
            modifier == GradeModifier.MINUS && allowsModifier(grade) -> -1
            else -> 0
        }
    return grade * 3 + step
}

data class LevelUp(
    val from: String,
    val to: String,
)

/**
 * "LEVEL UP" only when the newest confirmed grade of [movement] is higher than the previous
 * confirmed one (desktop `level_up`). Provisional estimates never count.
 */
fun levelUp(
    assessments: List<MmtAssessmentRow>,
    movement: Movement,
    side: Side?,
): LevelUp? {
    val confirmed = assessmentsOf(assessments, movement, side).filter { it.isConfirmed && it.clinicalGrade != null }
    val latest = confirmed.getOrNull(0) ?: return null
    val previous = confirmed.getOrNull(1) ?: return null
    val latestGrade = latest.clinicalGrade ?: return null
    val previousGrade = previous.clinicalGrade ?: return null
    val up =
        rank(latestGrade, latest.clinicalModifier?.let(GradeModifier::fromKey)) >
            rank(previousGrade, previous.clinicalModifier?.let(GradeModifier::fromKey))
    return if (up) LevelUp(confirmedGradeLabel(previous), confirmedGradeLabel(latest)) else null
}

/**
 * The exercise level a plan suggestion starts from: the lowest known grade of the two
 * movements, preferring a confirmed grade over the provisional estimate (desktop
 * `suggestion_level`). `null` until something is measured.
 */
fun suggestionLevel(
    assessments: List<MmtAssessmentRow>,
    side: Side?,
): Int? {
    val grades =
        Movement.entries.mapNotNull { movement ->
            val list = assessmentsOf(assessments, movement, side)
            list.firstOrNull { it.isConfirmed && it.clinicalGrade != null }?.clinicalGrade
                ?: list.firstOrNull { !it.isConfirmed && it.provisionalGrade != null }?.provisionalGrade
        }
    return grades.minOrNull()?.let(::exerciseLevel)
}

// ---- Formatting

fun formatDate(
    instant: Instant,
    zone: ZoneId = ZoneId.systemDefault(),
): String = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault()).format(instant.atZone(zone))

/** First word of a name for the greeting. */
fun firstName(fullName: String): String = fullName.trim().split(' ').firstOrNull { it.isNotBlank() } ?: fullName

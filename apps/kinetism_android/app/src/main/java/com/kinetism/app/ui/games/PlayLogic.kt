package com.kinetism.app.ui.games

import com.kinetism.app.ui.patient.exerciseLines
import com.kinetism.app.ui.patient.exerciseTitle
import com.kinetism.app.ui.patient.visiblePlans
import com.kinetism.app.ui.session.LiveArmState
import com.kinetism.app.ui.session.practiceOnly
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.APPLES_PER_ROUND
import com.kinetism.domain.game.Game
import com.kinetism.domain.game.GameEvent
import com.kinetism.domain.game.Mode
import com.kinetism.domain.game.pnf3d.Phase
import com.kinetism.domain.game.pnf3d.PnfEvent
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.model.GameSession
import com.kinetism.domain.model.UNLOCK_SCORE_PERCENT
import com.kinetism.domain.plans.Plan
import com.kinetism.domain.plans.PlanItem
import com.kinetism.domain.plans.PlanStatus
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/*
 * Pure rules of the game screens (desktop `ui/game_view.rs`: approved item, round reps, start
 * rules, voice lines and the result card; `supabase/sync.rs` `game_row` for the saved row).
 */

/** Plan-item id of the "Draw the Apple" warm-up: needs no plan, is practice only and never saved. */
const val WARMUP_APPLE_ID: String = "warmup-apple"

/** Rounds of a reach game's target sequence when the plan prescribes none (desktop `REACH_REPS`). */
const val DEFAULT_REACH_REPS: Int = 3

/** Repetitions of a 3D PNF diagonal round when the plan prescribes none. */
const val DEFAULT_PNF_REPS: Int = 8

/** Assistance mode whose rounds need the physiotherapist present (desktop start rule). */
const val SUPERVISED_RESISTANCE: String = "supervised_resistance"

fun defaultReps(level: GameLevel): Int = if (level.isReach()) DEFAULT_REACH_REPS else DEFAULT_PNF_REPS

/** The plan item's prescription when it has a usable one, otherwise the level's default (desktop `round_reps`). */
fun roundReps(
    prescribed: Int?,
    level: GameLevel,
): Int = prescribed?.takeIf { it > 0 } ?: defaultReps(level)

// ---- What the screen plays

sealed interface PlayTarget {
    /** The apple warm-up: practice, never saved. */
    data object Warmup : PlayTarget

    /** An item of a currently playable (approved, unexpired) plan with a game in the app. */
    data class Exercise(
        val plan: Plan,
        val item: PlanItem,
        val level: GameLevel,
    ) : PlayTarget

    /** Nothing to play: why, in the patient's words. */
    data class Unavailable(
        val title: String,
        val message: String,
    ) : PlayTarget
}

/**
 * The plan item behind [planItemId]. Only items of an approved, unexpired plan are played: the
 * database refuses rounds against anything else.
 */
fun resolvePlayTarget(
    planItemId: String,
    rows: List<PlanRow>,
    now: Instant,
): PlayTarget {
    if (planItemId == WARMUP_APPLE_ID) return PlayTarget.Warmup
    val plans = visiblePlans(rows)
    val owner = plans.firstOrNull { plan -> plan.isPlayable(now) && plan.items.any { it.id == planItemId } }
    if (owner == null) {
        val other = plans.firstOrNull { plan -> plan.items.any { it.id == planItemId } }
        return when (other?.effectiveStatus(now)) {
            null -> {
                PlayTarget.Unavailable(
                    "Exercise not found",
                    "This exercise is not in your plans any more. Open Exercises to see what you can play today.",
                )
            }

            PlanStatus.PENDING -> {
                PlayTarget.Unavailable(
                    "Waiting for Physiotherapist Approval",
                    "You cannot start this exercise until your physiotherapist approves the plan.",
                )
            }

            PlanStatus.EXPIRED, PlanStatus.APPROVED -> {
                PlayTarget.Unavailable(
                    "Your exercise plan has ended",
                    "This exercise belongs to a plan that is no longer valid. Ask your physiotherapist for a new plan from Exercises.",
                )
            }

            PlanStatus.REJECTED, PlanStatus.CHANGES_REQUESTED -> {
                PlayTarget.Unavailable(
                    "This plan was not approved",
                    "Your physiotherapist did not approve this plan, so its exercises cannot be played.",
                )
            }
        }
    }
    val item = owner.items.first { it.id == planItemId }
    val level =
        GameLevel.fromKey(item.exerciseKey)
            ?: return PlayTarget.Unavailable(
                "No game for this exercise yet",
                "${exerciseTitle(item.exerciseKey)} has no game in the app: follow your physiotherapist's instructions.",
            )
    return PlayTarget.Exercise(owner, item, level)
}

/** Everything a round is built from. */
data class RoundSpec(
    val level: GameLevel,
    val side: Side,
    /** The patient's best shoulder abduction, sizing the targets (null: the game's default). */
    val romDeg: Double?,
    val reps: Int,
    /** The approved plan item, or null for the warm-up. */
    val item: PlanItem?,
    val warmup: Boolean,
) {
    val title: String get() = if (warmup) "Warm-up: Draw the Apple" else exerciseTitle(level.key)

    val needsSupervisor: Boolean get() = item?.assistanceMode == SUPERVISED_RESISTANCE
}

fun roundSpec(
    target: PlayTarget,
    side: Side,
    romDeg: Double?,
): RoundSpec? = when (target) {
    PlayTarget.Warmup -> RoundSpec(GameLevel.APPLE_TRACE, side, romDeg, APPLES_PER_ROUND, item = null, warmup = true)
    is PlayTarget.Exercise -> RoundSpec(target.level, side, romDeg, roundReps(target.item.reps, target.level), target.item, warmup = false)
    is PlayTarget.Unavailable -> null
}

/** The 3D round for [spec] (a patient account always plays the 3D games, as on the desktop). */
fun buildGame(spec: RoundSpec): Game {
    val game =
        when {
            spec.level == GameLevel.APPLE_TRACE -> Game.newApple3d(spec.side, spec.romDeg)
            spec.level.isReach() -> Game.newReach(spec.level, spec.side, spec.romDeg, spec.reps)
            else -> Game.new3d(spec.level, spec.side, spec.romDeg, spec.reps, rotation = null)
        }
    game.practice = spec.warmup
    return game
}

/** The patient's best measured shoulder abduction on [side] (the games size their targets to it). */
fun bestAbductionPeak(
    measurements: List<MeasurementRow>,
    side: Side,
): Double? = measurements
    .asSequence()
    .filter { it.movement == Movement.SHOULDER_ABDUCTION.key && Side.fromKey(it.side) == side }
    .mapNotNull { row -> row.peakAngleDeg?.takeIf { it.isFinite() } }
    .maxOrNull()

// ---- Saving

/** Whether a finished round is practice: the warm-up, or the simulator outside the demo. */
fun isPracticeRound(
    warmup: Boolean,
    simulatorUsed: Boolean,
    isDemo: Boolean,
): Boolean = warmup || practiceOnly(simulatorUsed, isDemo)

private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

private fun percentField(value: Double): Double = if (value.isFinite()) value.coerceIn(0.0, 100.0) else 0.0

private fun finite(value: Double): Double = if (value.isFinite()) value else 0.0

/**
 * The saved row of a round (desktop `game_row`). Null when the round cannot be uploaded: the
 * apple level is not a plan exercise, and the item must be a server id.
 */
fun gameSessionRow(
    session: GameSession,
    item: PlanItem,
    clientId: String,
    simulated: Boolean,
): GameSessionRow? {
    if (session.level == GameLevel.APPLE_TRACE || !UUID_PATTERN.matches(item.id)) return null
    return GameSessionRow(
        clientId = clientId,
        patientId = session.patientId,
        planItemId = item.id,
        gameName = session.level.title,
        exerciseKey = item.exerciseKey,
        assistanceMode = item.assistanceMode,
        reps = session.reps.coerceAtLeast(0),
        cleanReps = session.cleanReps.coerceAtLeast(0),
        durationS = finite(session.durationSeconds).coerceAtLeast(0.0),
        maxAngleDeg = finite(session.maxElevationDeg),
        // Path accuracy only: forearm rotation is scored separately and is not invented here.
        spatialScore = percentField(session.accuracyPercent),
        gameScore = percentField(session.scorePercent),
        results =
        buildJsonObject {
            put("side", session.side.key)
            put("level_index", session.level.index)
            put("points", session.points)
            put("stars", session.stars)
            put("bombs_hit", session.bombsHit)
            put("max_combo", session.maxCombo)
            put("completion_percent", finite(session.completionPercent))
        },
        dataSource = if (simulated) MeasurementRow.DATA_SOURCE_SIMULATOR else MeasurementRow.DATA_SOURCE_LIVE,
        recordedAt = Timestamps.format(session.recordedAt ?: Instant.now()),
    )
}

/** What happens to a finished round: the row to save, or why it is not saved. */
data class SaveDecision(
    val row: GameSessionRow?,
    val notSavedReason: String?,
)

const val PRACTICE_NOT_SAVED: String = "Practice round — not saved"

fun decideSave(
    session: GameSession,
    item: PlanItem?,
    warmup: Boolean,
    simulatorUsed: Boolean,
    isDemo: Boolean,
    clientId: String,
): SaveDecision {
    if (isPracticeRound(warmup, simulatorUsed, isDemo) || item == null) return SaveDecision(null, PRACTICE_NOT_SAVED)
    val row =
        gameSessionRow(session, item, clientId, simulatorUsed)
            ?: return SaveDecision(null, "$PRACTICE_NOT_SAVED: this exercise is not part of exercise plans")
    return SaveDecision(row, null)
}

/** Best score (0-100) of earlier rounds of [exerciseKey]. */
fun bestScoreBefore(
    rows: List<GameSessionRow>,
    exerciseKey: String,
): Double? = rows.filter { it.exerciseKey == exerciseKey }.mapNotNull { r -> r.gameScore?.takeIf { it.isFinite() } }.maxOrNull()

/** The next level in the unlock chain became available with this round (desktop `apply_event` Finished). */
fun unlockedNow(
    level: GameLevel,
    bestBefore: Double?,
    scorePercent: Double,
): Boolean {
    if (level.next() == null) return false
    val before = bestBefore?.let { it >= UNLOCK_SCORE_PERCENT } ?: false
    return !before && scorePercent >= UNLOCK_SCORE_PERCENT
}

/** The unlock line of the result card (desktop `result_overlay`), only for saved rounds. */
fun unlockLine(
    level: GameLevel,
    scorePercent: Double,
    bestBefore: Double?,
    saved: Boolean,
): String? {
    if (!saved) return null
    val next = level.next() ?: return null
    return when {
        unlockedNow(level, bestBefore, scorePercent) -> "New level unlocked: ${next.title}. Your physiotherapist adds it to your plan."
        scorePercent < UNLOCK_SCORE_PERCENT -> "Score ${percentText(UNLOCK_SCORE_PERCENT)} to unlock the next level - keep going!"
        else -> null
    }
}

// ---- Voice

data class VoiceLine(
    val text: String,
    val urgent: Boolean,
)

/** Spoken encouragement for a game event (desktop `apply_event`). [GameEvent.Finished] needs the round: see [finishedLine]. */
fun voiceLine(event: GameEvent): VoiceLine? = when (event) {
    GameEvent.Go -> VoiceLine("Go!", true)
    GameEvent.TraceStarted -> VoiceLine("Great start! Follow the outline.", false)
    is GameEvent.TraceMilestone -> if (event.percent == 50) VoiceLine("Halfway there!", false) else null
    is GameEvent.AppleSliced -> VoiceLine(if (event.score >= 0.9) "Perfect apple!" else "Apple sliced!", true)
    is GameEvent.RepStarted -> if (event.rep == 1) VoiceLine("Slice the fruit!", false) else null
    is GameEvent.FruitSliced -> null
    is GameEvent.BombHit -> VoiceLine("Careful! Stay on the diagonal.", true)
    GameEvent.TargetReached -> null
    is GameEvent.Apple3dDone -> VoiceLine(if (event.score >= 0.9) "Perfect apple!" else "Apple done!", true)
    GameEvent.ReachedTop -> null
    is GameEvent.RepDone -> repDoneLine(event)
    is GameEvent.Finished -> null
}

private fun repDoneLine(event: GameEvent.RepDone): VoiceLine? = when {
    event.combo >= 2 -> VoiceLine("Combo ${event.combo}!", false)
    !event.clean -> VoiceLine("Good effort. Follow the dotted line.", false)
    else -> null
}

const val REP_NOT_COUNTED: String = "Movement tracking unavailable. This rep was not counted"

/** Spoken line for a raw 3D round event. */
fun rawVoiceLine(event: PnfEvent): VoiceLine? = if (event == PnfEvent.RepDiscarded) VoiceLine(REP_NOT_COUNTED, true) else null

/** Supportive on-screen lines for a raw 3D round event (desktop `round_feedback`). */
fun feedbackLines(event: PnfEvent): List<String>? = when (event) {
    is PnfEvent.RepScored -> event.result.feedback()
    PnfEvent.RepDiscarded -> listOf(REP_NOT_COUNTED)
    PnfEvent.Finished -> listOf("Round complete")
    else -> null
}

fun finishedLine(
    scorePercent: Double,
    stars: Int,
    practice: Boolean,
    unlocked: Boolean,
): VoiceLine {
    val score = String.format(Locale.ROOT, "%.0f", scorePercent)
    val text =
        when {
            practice -> "Practice round: $score percent."
            unlocked -> "Amazing! $score percent. New level unlocked!"
            stars == 3 -> "Brilliant! $score percent, three stars!"
            stars == 2 -> "Well done! $score percent."
            else -> "Good work! $score percent. Let's try again."
        }
    return VoiceLine(text, true)
}

/** The line spoken when a round starts (desktop `start_game`). */
fun introLine(level: GameLevel): String = when (level) {
    GameLevel.APPLE_TRACE -> "Let's draw an apple! Start at the glowing circle."
    GameLevel.PNF_D1 -> "Level one. Slice from your hip up across to the opposite ear."
    GameLevel.PNF_D2 -> "Level two. Draw your sword: slice from the opposite hip up and out."
    GameLevel.TABLETOP -> "Tabletop sliding. Slide your hand along the table to each glowing target."
    GameLevel.SUPINE -> "Supine lift. Lift your arm forward to each glowing target, then lower it."
    GameLevel.ISOMETRIC -> "Isometric hold. Move to the target and hold your arm still."
    GameLevel.ANTI_GRAVITY -> "Anti-gravity raise. Lift your arm out to the side to each target."
    GameLevel.FUNCTIONAL -> "Functional reach. Move your arm to each everyday position."
}

// ---- HUD and result wording

/** Whole percent; never "-0%" (an empty Rust-style sum is -0.0). */
fun percentText(value: Double): String = String.format(Locale.ROOT, "%.0f%%", if (value.isFinite() && abs(value) >= 0.5) value else 0.0)

/** Skip button: give up the current apple, or end a diagonal / reach round early (desktop labels). */
fun skipLabel(level: GameLevel): String = if (level == GameLevel.APPLE_TRACE) "Skip apple" else "End round"

/** "reps" for the diagonals, "rounds" for the reach sequences, "apples" for the apple. */
fun repNoun(level: GameLevel): String = when {
    level == GameLevel.APPLE_TRACE -> "apples"
    level.isReach() -> "rounds"
    else -> "reps"
}

/** The result card's facts line: "8 reps · 7 clean · shoulder up to 96°". */
fun resultSummary(
    level: GameLevel,
    reps: Int,
    cleanReps: Int,
    maxElevationDeg: Double,
): String {
    val clean = if (level == GameLevel.APPLE_TRACE) "perfect" else "clean"
    val shoulder = String.format(Locale.ROOT, "%.0f°", if (maxElevationDeg.isFinite()) maxElevationDeg else 0.0)
    return "$reps ${repNoun(level)} · $cleanReps $clean · shoulder up to $shoulder"
}

/**
 * The HUD's running score: the mean quality of what was tried so far (reps, apples, or a reach
 * game's targets, hit or missed). The saved score counts what was not done as zero, so this reads
 * like the result card from the first try and meets it at the end. Null before the first try.
 */
fun runningScore(game: Game): Double? {
    val fraction =
        when (val mode = game.mode) {
            is Mode.Pnf3d -> mode.round.results.map { it.spatialScore }.meanOrNull()
            is Mode.Apple3d -> mode.round.scores.meanOrNull()
            is Mode.Reach -> mode.round.let { r -> (r.hits + r.misses).takeIf { it > 0 }?.let { r.hits.toDouble() / it } }
            is Mode.Apple, is Mode.Pnf -> return game.scorePercent()
        }
    return fraction?.let { (it * 100.0).coerceIn(0.0, 100.0) }
}

private fun List<Double>.meanOrNull(): Double? = if (isEmpty()) null else sum() / size

/** Today's plan on the result card's arc. */
data class PlanToday(
    val total: Int,
    val done: Int,
    /** The segment this round just completed (it fills in), when it is its exercise's first today. */
    val fresh: Int?,
) {
    val left: Int get() = (total - done).coerceAtLeast(0)
}

/**
 * [plan]'s exercises done today for the result card, counting this round ([roundClientId], set only
 * when the round is kept for the physiotherapist) before it reaches [history].
 */
fun planToday(
    plan: Plan?,
    history: List<GameSessionRow>,
    itemId: String?,
    roundClientId: String?,
    today: LocalDate,
    zone: ZoneId,
): PlanToday? {
    if (plan == null || plan.items.isEmpty()) return null
    val before = exerciseLines(plan, history.filter { roundClientId == null || it.clientId != roundClientId }, today, zone)
    val newlyDone = roundClientId != null && before.any { it.item.id == itemId && !it.doneToday }
    val done = before.count { it.doneToday } + if (newlyDone) 1 else 0
    return PlanToday(plan.items.size, done, if (newlyDone) done - 1 else null)
}

/** The line under the result card's arc. */
fun leftTodayText(left: Int): String = when (left) {
    0 -> "All exercises done today"
    1 -> "One exercise left today"
    else -> "$left exercises left today"
}

// ---- The exercise screen before a round

/** The move in a few words, under the exercise's picture (the full description is behind the info button). */
fun moveCue(level: GameLevel): String = when (level) {
    GameLevel.APPLE_TRACE -> "Trace the apple in the air"
    GameLevel.PNF_D1 -> "Same-side hip, up across the face"
    GameLevel.PNF_D2 -> "Opposite hip, up and out"
    GameLevel.TABLETOP -> "Slide the hand on a table"
    GameLevel.SUPINE -> "Lying down, lift the arm up"
    GameLevel.ISOMETRIC -> "Hold the arm still on the target"
    GameLevel.ANTI_GRAVITY -> "Lift the arm out to the side"
    GameLevel.FUNCTIONAL -> "Reach to everyday places"
}

/** "How to move" in three words, one under each still (start, end, the way back); none for the warm-up. */
fun moveSteps(level: GameLevel): List<String> = when (level) {
    GameLevel.APPLE_TRACE -> emptyList()
    GameLevel.PNF_D1 -> listOf("Hip", "Across", "Back")
    GameLevel.PNF_D2 -> listOf("Hip", "Up & out", "Back")
    GameLevel.TABLETOP -> listOf("Start", "Slide", "Back")
    GameLevel.SUPINE -> listOf("Start", "Lift", "Down")
    GameLevel.ISOMETRIC -> listOf("Start", "Hold", "Down")
    GameLevel.ANTI_GRAVITY -> listOf("Start", "Lift", "Down")
    GameLevel.FUNCTIONAL -> listOf("Lap", "Reach", "Back")
}

/** The patient's rounds of one exercise: how many, the best score and the newest scores, oldest first. */
data class RoundStats(
    val rounds: Int,
    val best: Double?,
    val last: List<Double>,
)

/** [key]'s rounds in [history] for the exercise screen, with the [count] newest scores for "Last rounds". */
fun roundStats(
    history: List<GameSessionRow>,
    key: String,
    count: Int = 5,
): RoundStats {
    val mine = history.filter { it.exerciseKey == key }
    val scored =
        mine
            .mapNotNull { row -> row.gameScore?.takeIf { it.isFinite() }?.let { (Timestamps.parse(row.recordedAt) ?: Instant.EPOCH) to it } }
            .sortedBy { it.first }
            .map { it.second }
    return RoundStats(mine.size, scored.maxOrNull(), scored.takeLast(count))
}

/** Where [item] sits in [plan] for the dots under the picture: its number from 1 and the plan's size. */
fun planPosition(
    plan: Plan,
    item: PlanItem,
): Pair<Int, Int>? = plan.items.indexOfFirst { it.id == item.id }.takeIf { it >= 0 }?.let { (it + 1) to plan.items.size }

/** Reps done and prescribed (reach rounds, traced apples) for the HUD's tally. */
fun repTally(game: Game): Pair<Int, Int> = when (val mode = game.mode) {
    is Mode.Pnf3d -> minOf(mode.round.scoredReps(), mode.round.config.reps) to mode.round.config.reps
    is Mode.Reach -> minOf(mode.round.rep, mode.round.reps) to mode.round.reps
    is Mode.Apple3d -> minOf(mode.round.done, APPLES_PER_ROUND) to APPLES_PER_ROUND
    is Mode.Apple, is Mode.Pnf -> 0 to 0
}

/** Why nothing is scored right now, while playing (desktop `lab_tracking_message` and the reach canvases). */
fun trackingMessage(
    live: LiveArmState,
    mode: Mode,
): String? = when {
    !live.isCalibrated -> "Recalibration needed"
    !live.hasFreshData && mode is Mode.Pnf3d -> "Movement tracking unavailable"
    !live.hasFreshData -> "No live sensor data: the round is waiting"
    (mode is Mode.Pnf3d || mode is Mode.Reach || mode is Mode.Apple3d) && live.pose?.forearmDir == null -> "Movement tracking unavailable: forearm sensor not reporting"
    else -> null
}

/** What to do now, shown at the bottom while playing (desktop 3D canvases). */
fun instructionText(game: Game): String = when (val mode = game.mode) {
    is Mode.Pnf3d -> {
        when (mode.round.phase) {
            Phase.GO_TO_START -> "Move your hand to the glowing Start ring"
            Phase.SWIPE -> "Slice the fruit along the diagonal up to the Target"
            Phase.RETURN -> "Bring it back to Start"
            Phase.DONE -> ""
        }
    }

    is Mode.Reach -> {
        val r = mode.round
        val hint = r.kind.hint
        val label = r.current()?.label.orEmpty()
        if (label.isEmpty()) hint else "$label. $hint"
    }

    is Mode.Apple3d -> {
        val r = mode.round
        when {
            r.pause > 0.0 -> "Apple done! Next apple coming…"
            !r.tracer.started -> "Move your hand to the glowing START circle. The apple is in front of you."
            else -> "Follow the red outline with your hand: keep it at the right depth too"
        }
    }

    is Mode.Apple, is Mode.Pnf -> {
        ""
    }
}

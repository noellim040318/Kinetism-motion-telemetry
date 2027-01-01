package com.kinetism.domain.game

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.Frame
import com.kinetism.domain.game.pnf3d.PnfConfig
import com.kinetism.domain.game.pnf3d.PnfPattern
import com.kinetism.domain.game.pnf3d.RotationRule
import com.kinetism.domain.game.pnf3d.Round3d
import com.kinetism.domain.math.Pt
import com.kinetism.domain.math.fmax
import com.kinetism.domain.math.roundHalfAway
import com.kinetism.domain.math.rustSum
import com.kinetism.domain.math.toRadians
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.model.GameSession
import com.kinetism.domain.model.Patient
import com.kinetism.domain.model.UNLOCK_SCORE_PERCENT
import com.kinetism.domain.model.newId
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.sin
import com.kinetism.domain.game.pnf3d.PnfEvent as Pnf3dEvent

/*
 * Fruit-Ninja-style PNF shoulder game: logic, scoring, unlocks and streaks (desktop
 * `game/mod.rs`). Coordinates are in arm lengths with the shoulder at the origin, x to the
 * patient's right (screen right, mirror view) and y up; the 2D point helpers are in Pt.kt.
 */

const val APPLES_PER_ROUND: Int = 3
private const val COUNTDOWN = 3.0
private const val APPLE_PAUSE = 1.4

/** Diagonal length factor from the patient's best abduction range. */
fun reachFromRom(maxAbductionDeg: Double?): Double = maxAbductionDeg?.let { ((it - 20.0) / 110.0).coerceIn(0.5, 1.0) } ?: 0.9

/** Apple centre and radius sized to the patient's abduction range. */
fun appleGeometry(
    maxAbductionDeg: Double?,
    side: Side,
): Pair<Pt, Double> {
    val rom = (maxAbductionDeg ?: 100.0).coerceIn(30.0, 180.0)
    val radius = (0.12 + 0.18 * ((rom - 30.0) / 120.0)).coerceIn(0.12, 0.30)
    val elevation = (rom * 0.5).coerceIn(15.0, 70.0).toRadians()
    val reach = 0.92 - radius
    return Pair(Pt(side.sign * sin(elevation) * reach, -cos(elevation) * reach), radius)
}

fun starsFor(scorePercent: Double): Int = when {
    scorePercent >= 90.0 -> 3
    scorePercent >= UNLOCK_SCORE_PERCENT -> 2
    scorePercent >= 60.0 -> 1
    else -> 0
}

sealed class GameEvent {
    data object Go : GameEvent()

    data object TraceStarted : GameEvent()

    data class TraceMilestone(
        val percent: Int,
    ) : GameEvent()

    data class AppleSliced(
        val center: Pt,
        val radius: Double,
        val score: Double,
    ) : GameEvent()

    data class RepStarted(
        val rep: Int,
    ) : GameEvent()

    data class FruitSliced(
        val pos: Pt,
        val kind: FruitKind,
        val clean: Boolean,
    ) : GameEvent()

    data class BombHit(
        val pos: Pt,
    ) : GameEvent()

    data object ReachedTop : GameEvent()

    /** A reach target was held long enough (reach games). */
    data object TargetReached : GameEvent()

    /** One 3D apple outline was finished or given up (score 0..1). */
    data class Apple3dDone(
        val score: Double,
    ) : GameEvent()

    data class RepDone(
        val clean: Boolean,
        val combo: Int,
    ) : GameEvent()

    data class Finished(
        val score: Double,
        val stars: Int,
    ) : GameEvent()
}

sealed class Stage {
    data class Countdown(
        val secondsLeft: Double,
    ) : Stage()

    data object Playing : Stage()

    data object Finished : Stage()
}

class AppleRound(
    var tracer: AppleTracer,
) {
    var done: Int = 0
    var scores: MutableList<Double> = mutableListOf()
    val accuracies: MutableList<Double> = mutableListOf()
    val coverages: MutableList<Double> = mutableListOf()
    var pause: Double = 0.0
    var points: Long = 0

    fun deepCopy(): AppleRound {
        val c = AppleRound(tracer.deepCopy())
        c.done = done
        c.scores = scores.toMutableList()
        c.accuracies.addAll(accuracies)
        c.coverages.addAll(coverages)
        c.pause = pause
        c.points = points
        return c
    }
}

/** Level 0 in 3D: the same three apples, traced as an outline in 3D space. */
class Apple3dRound(
    var tracer: Apple3dTracer,
) {
    var done: Int = 0
    var scores: MutableList<Double> = mutableListOf()
    val accuracies: MutableList<Double> = mutableListOf()
    val coverages: MutableList<Double> = mutableListOf()
    var pause: Double = 0.0
    var points: Long = 0

    internal fun complete(): GameEvent {
        val score = tracer.score()
        scores.add(score)
        accuracies.add(tracer.accuracy())
        coverages.add(tracer.coverage())
        points += (score * 100.0).roundHalfAway().toLong()
        done += 1
        pause = APPLE_PAUSE
        return GameEvent.Apple3dDone(score)
    }

    fun deepCopy(): Apple3dRound {
        val c = Apple3dRound(tracer.deepCopy())
        c.done = done
        c.scores = scores.toMutableList()
        c.accuracies.addAll(accuracies)
        c.coverages.addAll(coverages)
        c.pause = pause
        c.points = points
        return c
    }
}

sealed class Mode {
    class Apple(
        val round: AppleRound,
    ) : Mode()

    /** Level 0 in 3D (see Apple3d.kt). */
    class Apple3d(
        val round: Apple3dRound,
    ) : Mode()

    class Pnf(
        val round: PnfRound,
    ) : Mode()

    /** Levels 1-2 in 3D: true 3D positions and collision (see the pnf3d package). */
    class Pnf3d(
        val round: Round3d,
    ) : Mode()

    /** Level 2 and 3 reach games in 3D. */
    class Reach(
        val round: ReachRound,
    ) : Mode()

    internal fun deepCopy(): Mode = when (this) {
        is Apple -> Apple(round.deepCopy())
        is Apple3d -> Apple3d(round.deepCopy())
        is Pnf -> Pnf(round.deepCopy())
        is Pnf3d -> Pnf3d(round.deepCopy())
        is Reach -> Reach(round.deepCopy())
    }
}

class Game private constructor(
    val level: GameLevel,
    val side: Side,
    val mode: Mode,
) {
    var stage: Stage = Stage.Countdown(COUNTDOWN)
        private set
    var elapsed: Double = 0.0
        private set
    var maxElevation: Double = 0.0
        private set

    /** The simulator drove this round at some point: show it, never save it. */
    var practice: Boolean = false

    /** Returns `true` while the countdown (or a finished game) consumes the step. */
    private fun countdown(
        dt: Double,
        events: MutableList<GameEvent>,
    ): Boolean = when (val s = stage) {
        Stage.Finished -> {
            true
        }

        is Stage.Countdown -> {
            val left = s.secondsLeft - dt
            if (left <= 0.0) {
                stage = Stage.Playing
                events.add(GameEvent.Go)
            } else {
                stage = Stage.Countdown(left)
            }
            true
        }

        Stage.Playing -> {
            false
        }
    }

    private fun trackElevation(elevationDeg: Double) {
        if (elevationDeg.isFinite()) {
            maxElevation = fmax(maxElevation, elevationDeg)
        }
    }

    /**
     * One step of a 3D apple round. [hand] is `null` when the arm is not tracked: the clock
     * stops and nothing is traced.
     */
    fun updateApple3d(
        hand: Hand?,
        elevationDeg: Double,
        dt: Double,
    ): List<GameEvent> {
        val events = mutableListOf<GameEvent>()
        if (countdown(dt, events)) return events
        val round = (mode as? Mode.Apple3d)?.round ?: return events
        var finished = false
        if (round.pause > 0.0) {
            // The short pause between apples runs on the wall clock.
            elapsed += dt
            round.pause -= dt
            if (round.pause <= 0.0) {
                if (round.done >= APPLES_PER_ROUND) {
                    finished = true
                } else {
                    round.tracer = Apple3dTracer(round.tracer.path)
                }
            }
        } else if (hand != null) {
            elapsed += dt
            trackElevation(elevationDeg)
            for (e in round.tracer.update(hand.pos, dt)) {
                when (e) {
                    TraceEvent.Started -> events.add(GameEvent.TraceStarted)
                    is TraceEvent.Milestone -> events.add(GameEvent.TraceMilestone(e.percent))
                    TraceEvent.Completed -> events.add(round.complete())
                }
            }
        }
        if (finished) {
            finish(events)
        }
        return events
    }

    /** One step of a reach round. [hand] is `null` when the arm is not tracked. */
    fun updateReach(
        hand: Hand?,
        elevationDeg: Double,
        dt: Double,
    ): List<GameEvent> {
        val events = mutableListOf<GameEvent>()
        if (countdown(dt, events)) return events
        // The clock only runs while the arm is tracked.
        if (hand != null) {
            elapsed += dt
            trackElevation(elevationDeg)
        }
        var finished = false
        val round = (mode as? Mode.Reach)?.round
        if (round != null) {
            for (e in round.update(hand, dt)) {
                when (e) {
                    is ReachEvent.TargetHit -> events.add(GameEvent.TargetReached)
                    is ReachEvent.TargetMissed -> Unit
                    is ReachEvent.RepDone -> events.add(GameEvent.RepDone(e.clean, 0))
                    ReachEvent.Finished -> finished = true
                }
            }
        }
        if (finished) {
            finish(events)
        }
        return events
    }

    /**
     * One step of a 3D round. [frame] is `null` whenever tracking is unavailable (sensor gap, no
     * calibration): nothing is scored then. Returns the game events and the raw 3D round events.
     */
    fun update3d(
        frame: Frame?,
        elevationDeg: Double,
        dt: Double,
    ): Pair<List<GameEvent>, List<Pnf3dEvent>> {
        val events = mutableListOf<GameEvent>()
        val raw = mutableListOf<Pnf3dEvent>()
        if (countdown(dt, events)) return Pair(events, raw)
        elapsed += dt
        trackElevation(elevationDeg)
        var finished = false
        val round = (mode as? Mode.Pnf3d)?.round
        if (round != null) {
            for (e in round.update(frame, dt)) {
                when (e) {
                    is Pnf3dEvent.RepStarted -> events.add(GameEvent.RepStarted(e.rep))
                    is Pnf3dEvent.Sliced -> events.add(GameEvent.FruitSliced(Pt(e.pos.x, e.pos.z), e.kind, true))
                    Pnf3dEvent.ReachedTop -> events.add(GameEvent.ReachedTop)
                    is Pnf3dEvent.RepScored -> events.add(GameEvent.RepDone(e.result.reachedTop && e.result.fruitsSliced == e.result.fruitsTotal, 0))
                    Pnf3dEvent.Finished -> finished = true
                    Pnf3dEvent.RepDiscarded, Pnf3dEvent.TrackingLost -> Unit
                }
                raw.add(e)
            }
        }
        if (finished) {
            finish(events)
        }
        return Pair(events, raw)
    }

    fun points(): Long = when (mode) {
        is Mode.Apple -> mode.round.points
        is Mode.Pnf -> mode.round.points
        is Mode.Pnf3d -> mode.round.points
        is Mode.Reach -> mode.round.points
        is Mode.Apple3d -> mode.round.points
    }

    fun scorePercent(): Double {
        val fraction =
            when (mode) {
                is Mode.Apple -> mode.round.scores.rustSum() / APPLES_PER_ROUND.toDouble()
                is Mode.Pnf -> mode.round.scoreFraction()
                is Mode.Pnf3d -> mode.round.spatialFraction()
                is Mode.Reach -> mode.round.scoreFraction()
                is Mode.Apple3d -> mode.round.scores.rustSum() / APPLES_PER_ROUND.toDouble()
            }
        return (fraction * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * Score rounded to 0.1 %: the value that is saved and shown, and the one stars and unlocking
     * use, so every screen agrees at the 60/80/90 % lines.
     */
    fun finalScore(): Double = (scorePercent() * 10.0).roundHalfAway() / 10.0

    fun stars(): Int = starsFor(finalScore())

    private fun finish(events: MutableList<GameEvent>) {
        stage = Stage.Finished
        events.add(GameEvent.Finished(finalScore(), stars()))
    }

    private fun completeApple(
        round: AppleRound,
        events: MutableList<GameEvent>,
    ) {
        val score = round.tracer.score()
        round.scores.add(score)
        round.accuracies.add(round.tracer.accuracy())
        round.coverages.add(round.tracer.coverage())
        round.points += (score * 100.0).roundHalfAway().toLong()
        round.done += 1
        round.pause = APPLE_PAUSE
        events.add(GameEvent.AppleSliced(round.tracer.path.center, round.tracer.path.radius, score))
    }

    /** Give up on the current apple (Level 0) or end the round early (Levels 1-2 and the reach games). */
    fun skip(): List<GameEvent> {
        val events = mutableListOf<GameEvent>()
        if (stage == Stage.Finished) return events
        when (mode) {
            is Mode.Apple -> {
                val round = mode.round
                if (round.pause <= 0.0) {
                    completeApple(round, events)
                    if (round.done >= APPLES_PER_ROUND) {
                        finish(events)
                    }
                }
            }

            is Mode.Apple3d -> {
                val round = mode.round
                if (round.pause <= 0.0) {
                    events.add(round.complete())
                    if (round.done >= APPLES_PER_ROUND) {
                        finish(events)
                    }
                }
            }

            is Mode.Pnf, is Mode.Pnf3d, is Mode.Reach -> finish(events)
        }
        return events
    }

    /**
     * The hand was not followed for a while (pause or sensor dropout): the next sample starts a
     * new stroke rather than a slice across the gap.
     */
    fun interrupt() {
        // The apple tracers only test single hand positions, never segments; the 3D one also
        // looks ahead along the outline, which must not reach across a gap.
        when (mode) {
            is Mode.Pnf -> mode.round.interrupt()
            is Mode.Pnf3d -> mode.round.interrupt()
            is Mode.Reach -> mode.round.interrupt()
            is Mode.Apple3d -> mode.round.tracer.interrupt()
            is Mode.Apple -> Unit
        }
    }

    /** One step of a 2D round (the apple outline or a 2D PNF diagonal). */
    fun update(
        hand: Pt,
        elevationDeg: Double,
        dt: Double,
    ): List<GameEvent> {
        val events = mutableListOf<GameEvent>()
        if (countdown(dt, events)) return events
        elapsed += dt
        trackElevation(elevationDeg)
        var finished = false
        when (mode) {
            is Mode.Apple -> {
                val round = mode.round
                if (round.pause > 0.0) {
                    round.pause -= dt
                    if (round.pause <= 0.0) {
                        if (round.done >= APPLES_PER_ROUND) {
                            finished = true
                        } else {
                            round.tracer = AppleTracer(round.tracer.path)
                        }
                    }
                } else {
                    for (e in round.tracer.update(hand, dt)) {
                        when (e) {
                            TraceEvent.Started -> events.add(GameEvent.TraceStarted)
                            is TraceEvent.Milestone -> events.add(GameEvent.TraceMilestone(e.percent))
                            TraceEvent.Completed -> completeApple(round, events)
                        }
                    }
                }
            }

            is Mode.Pnf3d, is Mode.Reach, is Mode.Apple3d -> Unit

            is Mode.Pnf -> {
                for (e in mode.round.update(hand, dt)) {
                    when (e) {
                        is PnfEvent.RepStarted -> events.add(GameEvent.RepStarted(e.rep))
                        is PnfEvent.Sliced -> events.add(GameEvent.FruitSliced(e.pos, e.kind, e.clean))
                        is PnfEvent.Bomb -> events.add(GameEvent.BombHit(e.pos))
                        PnfEvent.ReachedTop -> events.add(GameEvent.ReachedTop)
                        is PnfEvent.RepDone -> events.add(GameEvent.RepDone(e.clean, e.combo))
                        PnfEvent.Finished -> finished = true
                    }
                }
            }
        }
        if (finished) {
            finish(events)
        }
        return events
    }

    /**
     * The round as a session record. [source] is the writing app ([com.kinetism.domain.model.SOURCE_ANDROID]
     * here). The saved score is [finalScore], so stars and unlocking agree at the boundaries.
     */
    fun toSession(
        patient: Patient,
        recordedAt: Instant,
        source: String,
    ): GameSession {
        val reps: Int
        val cleanReps: Int
        val bombsHit: Int
        val maxCombo: Int
        val accuracy: Double
        val completion: Double
        when (mode) {
            is Mode.Apple -> {
                val a = mode.round
                val n = APPLES_PER_ROUND.toDouble()
                reps = a.done
                cleanReps = a.scores.count { it >= 0.9 }
                bombsHit = 0
                maxCombo = 0
                accuracy = a.accuracies.rustSum() / n * 100.0
                completion = a.coverages.rustSum() / n * 100.0
            }

            is Mode.Apple3d -> {
                val a = mode.round
                val n = APPLES_PER_ROUND.toDouble()
                reps = a.done
                cleanReps = a.scores.count { it >= 0.9 }
                bombsHit = 0
                maxCombo = 0
                accuracy = a.accuracies.rustSum() / n * 100.0
                completion = a.coverages.rustSum() / n * 100.0
            }

            is Mode.Pnf -> {
                val r = mode.round
                reps = r.repScores.size
                cleanReps = r.cleanReps
                bombsHit = r.bombsHit
                maxCombo = r.maxCombo
                accuracy = r.sessionAccuracy() * 100.0
                completion = r.repScores.size.toDouble() / r.repsTotal.toDouble() * 100.0
            }

            is Mode.Reach -> {
                val r = mode.round
                val total = r.totalTargets().toDouble()
                reps = r.rep
                cleanReps = r.cleanReps
                bombsHit = 0
                maxCombo = 0
                accuracy = r.hits.toDouble() / total * 100.0
                completion = r.rep.toDouble() / r.reps.toDouble() * 100.0
            }

            is Mode.Pnf3d -> {
                val r = mode.round
                val n = maxOf(r.results.size, 1).toDouble()
                reps = r.scoredReps()
                cleanReps = r.results.count { it.reachedTop && it.fruitsSliced == it.fruitsTotal }
                bombsHit = 0
                maxCombo = 0
                accuracy = r.results.map { it.withinTolerance }.rustSum() / n * 100.0 * (if (r.results.isEmpty()) 0.0 else 1.0)
                completion = r.scoredReps().toDouble() / r.config.reps.toDouble() * 100.0
            }
        }
        return GameSession(
            id = newId("game"),
            patientId = patient.id,
            patientName = patient.name,
            side = side,
            level = level,
            scorePercent = finalScore(),
            points = points(),
            stars = stars(),
            reps = reps,
            cleanReps = cleanReps,
            bombsHit = bombsHit,
            maxCombo = maxCombo,
            accuracyPercent = (accuracy * 10.0).roundHalfAway() / 10.0,
            completionPercent = (completion * 10.0).roundHalfAway() / 10.0,
            durationSeconds = (elapsed * 10.0).roundHalfAway() / 10.0,
            maxElevationDeg = (maxElevation * 10.0).roundHalfAway() / 10.0,
            recordedAt = recordedAt,
            source = source,
            planItemId = null,
            assistanceMode = null,
        )
    }

    /** An independent copy of the whole game, random generators included (Rust `Clone`). */
    fun deepCopy(): Game {
        val c = Game(level, side, mode.deepCopy())
        c.stage = stage
        c.elapsed = elapsed
        c.maxElevation = maxElevation
        c.practice = practice
        return c
    }

    companion object {
        /** A 2D round: the apple outline for [GameLevel.APPLE_TRACE], otherwise a 2D PNF diagonal. */
        fun new(
            level: GameLevel,
            side: Side,
            maxAbductionDeg: Double?,
            reps: Int,
            bombs: Boolean,
            seed: Long,
        ): Game {
            val mode =
                if (level == GameLevel.APPLE_TRACE) {
                    val (center, radius) = appleGeometry(maxAbductionDeg, side)
                    Mode.Apple(AppleRound(AppleTracer(applePath(center, radius))))
                } else {
                    Mode.Pnf(PnfRound(level, side, reachFromRom(maxAbductionDeg), reps, bombs, seed))
                }
            return Game(level, side, mode)
        }

        /**
         * Levels 1-2 played in 3D: D1 or D2 flexion, with the reach sized to the patient's
         * abduction range exactly like the 2D game. Scoring, stars, unlocking and saving use the
         * same session fields as the 2D game.
         */
        fun new3d(
            level: GameLevel,
            side: Side,
            maxAbductionDeg: Double?,
            reps: Int,
            rotation: RotationRule?,
        ): Game {
            val pattern = if (level == GameLevel.PNF_D1) PnfPattern.D1_FLEXION else PnfPattern.D2_FLEXION
            val config = PnfConfig(pattern, side, reach = reachFromRom(maxAbductionDeg), reps = reps, rotation = rotation)
            return Game(level, side, Mode.Pnf3d(Round3d(config)))
        }

        /** A reach game (level 2 tabletop sliding or supine lift, level 3 games) in 3D. */
        fun newReach(
            level: GameLevel,
            side: Side,
            maxAbductionDeg: Double?,
            reps: Int,
        ): Game {
            val kind =
                when (level) {
                    GameLevel.SUPINE -> ReachKind.SUPINE
                    GameLevel.ISOMETRIC -> ReachKind.ISOMETRIC
                    GameLevel.ANTI_GRAVITY -> ReachKind.ANTI_GRAVITY
                    GameLevel.FUNCTIONAL -> ReachKind.FUNCTIONAL
                    else -> ReachKind.TABLETOP
                }
            return Game(level, side, Mode.Reach(ReachRound(kind, side, maxAbductionDeg, reps)))
        }

        /** Level 0 played in 3D: three apples, each an outline in 3D space. */
        fun newApple3d(
            side: Side,
            maxAbductionDeg: Double?,
        ): Game = Game(GameLevel.APPLE_TRACE, side, Mode.Apple3d(Apple3dRound(Apple3dTracer(apple3dPath(side, maxAbductionDeg)))))
    }
}

fun bestScore(
    games: List<GameSession>,
    level: GameLevel,
): Double? {
    var best: Double? = null
    for (g in games) {
        if (g.level == level) {
            best = best?.let { fmax(it, g.scorePercent) } ?: g.scorePercent
        }
    }
    return best
}

/** A level unlocks once the previous level scored at least 80%. */
fun isUnlocked(
    games: List<GameSession>,
    level: GameLevel,
    physioOverride: Boolean,
): Boolean {
    if (physioOverride) return true
    val prev = level.previous() ?: return true
    return bestScore(games, prev)?.let { it >= UNLOCK_SCORE_PERCENT } ?: false
}

/** Consecutive days in [zone] (desktop: the local time zone) with at least one game, ending [today] (or yesterday). */
fun streakDays(
    games: List<GameSession>,
    today: LocalDate,
    zone: ZoneId = ZoneId.systemDefault(),
): Int {
    val days = games.mapNotNull { g -> g.recordedAt?.atZone(zone)?.toLocalDate() }.toSortedSet()
    var day = if (today in days) today else previousDay(today) ?: return 0
    var streak = 0
    while (day in days) {
        streak += 1
        day = previousDay(day) ?: break
    }
    return streak
}

/** chrono `NaiveDate::pred_opt`: `null` before the first representable date. */
private fun previousDay(day: LocalDate): LocalDate? = if (day == LocalDate.MIN) null else day.minusDays(1)

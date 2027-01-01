package com.kinetism.app.demo

import com.kinetism.domain.game.Game
import com.kinetism.domain.game.Mode

/*
 * Outcomes of a game round. A diagonal is judged from the measured poses by the shared engine,
 * along the round's own path. A reach game keeps its own repetitions: a clean one is complete,
 * and nothing more than "a target was not reached" is claimed about the others. The apple
 * outline has a score and no repetitions.
 */
class GameEvaluation private constructor(
    private val game: Game,
    private val engine: MovementEvaluator?,
) {
    private val reach = (game.mode as? Mode.Reach)?.round
    private val reachAttempts = mutableListOf<Attempt>()
    private var repStartMs = 0L
    private var cleanSeen = 0
    private var hitsAtRepStart = 0
    private var gapsAtRepStart: Int? = null

    val attempts: List<Attempt> get() = engine?.attempts ?: reachAttempts

    fun tick(
        tMs: Long,
        sample: PoseSample?,
        handGaps: Int,
    ) {
        if (engine != null) {
            if (sample != null) engine.push(tMs, sample)
            return
        }
        val round = reach ?: return
        val gapsBefore = gapsAtRepStart ?: handGaps.also { gapsAtRepStart = it }
        if (round.rep <= reachAttempts.size) return
        val clean = round.cleanReps > cleanSeen
        val gapped = handGaps != gapsBefore
        add(
            tMs,
            if (clean) {
                Outcome.COMPLETE to listOf(Reason.ALL_CRITERIA_MET)
            } else if (gapped) {
                Outcome.UNASSESSABLE to listOf(Reason.MEASUREMENT_GAP, Reason.TARGET_TIMEOUT)
            } else {
                Outcome.INCOMPLETE to listOf(Reason.TARGET_TIMEOUT)
            },
        )
        cleanSeen = round.cleanReps
        hitsAtRepStart = round.hits
        gapsAtRepStart = handGaps
    }

    private fun add(
        tMs: Long,
        result: Pair<Outcome, List<Reason>>,
    ) {
        reachAttempts += Attempt(reachAttempts.size + 1, 1, result.first, result.second, repStartMs, tMs)
        repStartMs = tMs
    }

    fun close(
        tMs: Long,
        status: String,
    ) {
        engine?.stop(tMs, status)
        val round = reach ?: return
        // A repetition with a target already reached was under way; stopping for pain is not a failure.
        if (status == SessionEnd.STOPPED && round.rep < round.reps && round.hits > hitsAtRepStart) {
            add(tMs, Outcome.INCOMPLETE to listOf(Reason.ENDED_EARLY))
            hitsAtRepStart = round.hits
        }
    }

    companion object {
        /** Null for a game that has no repetitions to judge. */
        fun of(
            game: Game,
            key: String,
            headingMeasured: Boolean,
        ): GameEvaluation? = when (val mode = game.mode) {
            is Mode.Pnf3d -> {
                val config = mode.round.config
                val engine = MovementEvaluator(pathProfile(config, key), config.side, headingMeasured, repsPerSet = config.reps)
                GameEvaluation(game, engine)
            }
            is Mode.Reach -> GameEvaluation(game, null)
            else -> null
        }
    }
}

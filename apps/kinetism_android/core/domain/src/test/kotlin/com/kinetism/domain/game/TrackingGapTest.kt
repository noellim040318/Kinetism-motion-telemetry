package com.kinetism.domain.game

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.Frame
import com.kinetism.domain.game.pnf3d.Phase
import com.kinetism.domain.game.pnf3d.PnfConfig
import com.kinetism.domain.game.pnf3d.PnfPattern
import com.kinetism.domain.game.pnf3d.Round3d
import com.kinetism.domain.game.pnf3d.START_DWELL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a lost tracking must not earn. SYNTHETIC hand positions taken from the round itself. */
class TrackingGapTest {
    private val path = apple3dPath(Side.RIGHT, null)

    private fun tracedTo(checkpoint: Int) = Apple3dTracer(path).also {
        for (i in 0..checkpoint) it.update(path.points[i], 0.05)
    }

    @Test
    fun afterAGapTheAppleTraceDoesNotJumpAhead() {
        val uninterrupted = tracedTo(10)
        val interrupted = tracedTo(10)
        val next = interrupted.next
        // The first position that is off the next checkpoint, so only looking ahead can credit it.
        val ahead = (next until path.points.size).first { (path.points[it] - path.points[next]).length() > interrupted.tolerance }

        uninterrupted.update(path.points[ahead], 0.05)
        assertTrue(uninterrupted.next > next, "without a gap the look-ahead still applies")

        interrupted.interrupt()
        interrupted.update(path.points[ahead], 0.05)
        assertEquals(next, interrupted.next, "the checkpoints passed unseen are not credited")
        interrupted.update(path.points[next], 0.05)
        assertTrue(interrupted.next > next, "back at the next checkpoint, the trace goes on")
    }

    @Test
    fun aGapBeforeTheStartDoesNotChangeTheStart() {
        val uninterrupted = Apple3dTracer(path)
        val interrupted = Apple3dTracer(path)
        interrupted.interrupt()
        for (tracer in listOf(uninterrupted, interrupted)) {
            tracer.update(path.points[0], 0.05)
            tracer.update(path.points[5], 0.05)
        }
        assertEquals(uninterrupted.next, interrupted.next)
    }

    @Test
    fun aReachHoldIsNotCarriedAcrossAGap() {
        val round = ReachRound(ReachKind.SUPINE, Side.RIGHT, null, 1)
        val target = checkNotNull(round.current())
        val hand = checkNotNull(Hand.fromWrist(target.anchor(round.reach)))
        round.update(hand, 0.4)
        round.update(null, 30.0)
        round.update(hand, 0.4)
        assertEquals(0, round.hits)
        assertEquals(0, round.misses)
        assertEquals(0.8, round.waited, 1e-9)
    }

    @Test
    fun theFirstMeasurementAfterAGapSlicesNothing() {
        val round = Round3d(PnfConfig(PnfPattern.D1_FLEXION, Side.RIGHT, reach = 0.9, reps = 1, rotation = null))
        val start = round.trajectory.start
        round.update(Frame(start, start, null), START_DWELL)
        assertEquals(Phase.SWIPE, round.phase)
        val fruit = round.fruits.first().pos
        val onFruit = Frame(fruit, fruit, null)
        round.update(null, 0.02)
        round.update(onFruit, 0.02)
        assertEquals(0, round.fruits.count { it.sliced }, "no stroke reaches this position")
        assertEquals(0L, round.points)
        round.update(onFruit, 0.02)
        assertEquals(1, round.fruits.count { it.sliced }, "measured again, play goes on")
    }
}

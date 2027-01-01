package com.kinetism.app.ui.games

import com.kinetism.domain.game.Mode
import com.kinetism.domain.game.pnf3d.Phase
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.sim.Scenario
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val FOREARM_WARNING = "Movement tracking unavailable: forearm sensor not reporting"

/** Hand games while the forearm sensor, or everything, stops reporting. */
class ForearmGapGameTest : GameRig() {
    @Test
    fun aMissingForearmHitsNoReachTargetAndFinishesNothing() {
        for (level in listOf(GameLevel.TABLETOP, GameLevel.SUPINE, GameLevel.ANTI_GRAVITY)) {
            val round = Round(level)
            round.dropForearm()
            val waited = round.reach.waited
            assertTrue(waited < 0.1)
            round.play(60.0)
            assertEquals(0, round.reach.hits, level.name)
            assertEquals(0, round.reach.rep)
            assertEquals(0, round.reach.points)
            assertEquals(waited, round.reach.waited, "the target clock stands still")
            assertNull(round.session.result)
            assertTrue(saved.isEmpty())
            // The upper arm is still followed.
            assertTrue(assertNotNull(round.arm.state.value.pose).elevationDeg > 5.0)
            sensors = Sensors.BOTH
        }
    }

    @Test
    fun theStraightArmFallbackNeverCountsAsBeingOnATarget() {
        // The first supine target is 36 degrees straight ahead.
        val round = Round(GameLevel.SUPINE)
        round.pose(36.0, 90.0, 3.0)
        assertEquals(0, round.reach.hits, "measured, elbow bent: the hand is off the target")
        sensors = Sensors.UPPER_ONLY
        round.play(3.0)
        assertEquals(0, round.reach.hits, "the upper arm points at the target, the hand is unknown")
        sensors = Sensors.BOTH
        round.pose(36.0, 0.0, 3.0)
        assertEquals(1, round.reach.hits, "measured on the target: a hit as before")
    }

    @Test
    fun nothingIsHitBetweenThePositionsBeforeAndAfterAGap() {
        val round = Round(GameLevel.SUPINE)
        round.pose(10.0, 0.0, 1.0)
        sensors = Sensors.UPPER_ONLY
        round.pose(36.0, 0.0, 3.0)
        sensors = Sensors.BOTH
        round.pose(70.0, 0.0, 3.0)
        assertEquals(0, round.reach.hits)
        assertEquals(0.0, round.reach.hold)
    }

    @Test
    fun hitsEarnedBeforeADropoutStayAndPlayResumesAfterIt() {
        val round = Round(GameLevel.SUPINE)
        round.until { reach.hits == 1 }
        assertNull(round.session.hud.tracking)
        sensors = Sensors.UPPER_ONLY
        round.play(10.0)
        assertEquals(1, round.reach.hits)
        assertEquals(FOREARM_WARNING, round.session.hud.tracking)
        sensors = Sensors.BOTH
        round.play(60.0)
        assertEquals(100.0, assertNotNull(round.session.result).scorePercent)
        assertEquals(1, saved.size)
    }

    @Test
    fun silenceEarnsNothingFromTheLastPosition() {
        val round = Round(GameLevel.SUPINE)
        round.until { reach.hold > 0.0 }
        sensors = Sensors.SILENT
        round.play(10.0)
        assertEquals(0, round.reach.hits)
        assertEquals(0.0, round.reach.hold)
        assertNull(round.session.hud.tracking?.takeIf { it == FOREARM_WARNING })
    }

    @Test
    fun aSingleDroppedForearmFrameRestartsTheHoldEvenBetweenDisplayFrames() {
        val round = Round(GameLevel.SUPINE)
        round.until { reach.hold > 0.3 }
        // One notification without the forearm, then a complete one, both before the next frame.
        val (upper, forearm) = round.arm.simArm.quats()
        port.pushSimulated(upper, null)
        port.pushSimulated(upper, forearm)
        round.step()
        assertTrue(round.reach.hold < 0.1, "hold ${round.reach.hold}")
    }

    @Test
    fun onlyTheMeasuredPartOfTheArmIsDrawn() {
        val round = Round(GameLevel.SUPINE)
        val whole = ArmMesh().build(assertNotNull(round.session.shown)).size
        sensors = Sensors.UPPER_ONLY
        round.play(0.5)
        val shown = assertNotNull(round.session.shown)
        val partial = ArmMesh().build(shown).faces()
        assertTrue(partial.size < whole, "${partial.size} of $whole faces")
        // Nothing reaches beyond the elbow and its joint.
        val limit = (shown.elbow - shown.shoulder).length() + 0.1
        assertTrue(partial.all { face -> face.v.all { (it - shown.shoulder).length() <= limit } })
        sensors = Sensors.BOTH
        round.play(0.5)
        assertEquals(whole, ArmMesh().build(assertNotNull(round.session.shown)).size)
    }

    @Test
    fun aMissingForearmLeavesTheAppleTraceAndItsAccuracyAlone() {
        val round = Round(GameLevel.TABLETOP, warmup = true)
        round.until { tracer.next > 5 }
        round.dropForearm()
        val next = round.tracer.next
        val elapsed = round.tracer.elapsed
        val accuracy = round.tracer.accuracy()
        val score = round.tracer.score()
        round.play(10.0)
        assertEquals(next, round.tracer.next)
        assertEquals(elapsed, round.tracer.elapsed)
        assertEquals(accuracy, round.tracer.accuracy())
        assertEquals(score, round.tracer.score())
        assertEquals(FOREARM_WARNING, round.session.hud.tracking)
        sensors = Sensors.BOTH
        // The warning clears with the first complete frame.
        round.until { arm.state.value.pose?.forearmDir != null }
        assertNull(round.session.hud.tracking)
        round.until { tracer.done }
    }

    @Test
    fun aStalePoseAloneNeverCompletesAHold() {
        for (silent in listOf(Sensors.SILENT, Sensors.FOREARM_ONLY)) {
            val round = Round(GameLevel.SUPINE)
            round.until { reach.hold >= 0.4 }
            assertEquals(0, round.reach.hits)
            sensors = silent
            round.play(10.0)
            assertEquals(0, round.reach.hits, silent.name)
            assertEquals(0, round.reach.points)
            assertEquals(0.0, round.reach.hold)
            sensors = Sensors.BOTH
        }
    }

    @Test
    fun aStationaryMeasuredHandStillCompletesTheHold() {
        val round = Round(GameLevel.SUPINE)
        round.pose(36.0, 0.0, 1.5)
        assertEquals(1, round.reach.hits)
    }

    @Test
    fun aStalePoseAloneNeverStartsADiagonal() {
        val round = Round(GameLevel.PNF_D1)
        val pnf = assertIs<Mode.Pnf3d>(round.game.mode).round
        // The autopilot waits at the start of the diagonal; stop just short of the start dwell.
        round.session.autoPlay = false
        round.arm.simApplyState(Scenario.D1_FLEXION.sampleFor(pnf.config, 0.0).state)
        round.play(0.2)
        assertEquals(Phase.GO_TO_START, pnf.phase)
        sensors = Sensors.SILENT
        round.play(5.0)
        assertEquals(Phase.GO_TO_START, pnf.phase)
        assertEquals(0, pnf.rep)
        sensors = Sensors.BOTH
        round.play(1.0)
        assertEquals(Phase.SWIPE, pnf.phase, "a measured hand still starts it")
    }
}

package com.kinetism.app.demo

import com.kinetism.data.demo.DemoIds
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmState
import com.kinetism.domain.kinematics.JointPose
import com.kinetism.domain.kinematics.skeleton
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Every evaluation profile against the ways an attempt can go. */
class EvaluationTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val keys = FunctionalTasks.all.map { it.key } + listOf("pnf_d1", "pnf_d2")

    /** Feeds an evaluator poses as a sensor would: one every 40 ms. */
    private class Drive(
        val key: String,
        val side: Side = Side.RIGHT,
        headingMeasured: Boolean = true,
    ) {
        val profile = checkNotNull(profileFor(key, side))
        val evaluator = MovementEvaluator(profile, side, headingMeasured = headingMeasured)
        var ms = 0L
        var state = profile.start
        var forearm = true

        fun sample(s: ArmState = state): PoseSample {
            val sk = s.skeleton(side)
            fun list(v: com.kinetism.domain.math.Vec3) = listOf(v.x, v.y, v.z)
            return PoseSample(ms, list(sk.upperDir), if (forearm) list(sk.forearmDir) else null)
        }

        fun frame(after: Long = 40) {
            ms += after
            evaluator.push(ms, sample())
            if (evaluator.awaitingConfirmation) evaluator.confirm(ms)
        }

        fun hold(durationMs: Long) = repeat((durationMs / 40).toInt()) { frame() }

        fun move(
            to: ArmState,
            durationMs: Long = 800,
        ) {
            val from = state
            val frames = (durationMs / 40).toInt()
            for (i in 1..frames) {
                state = between(from, to, i.toDouble() / frames)
                frame()
            }
        }

        fun begin() = hold(800)

        fun visit(index: Int) {
            val goal = profile.goals[index]
            move(goal.state)
            hold((goal.holdS * 1000).toLong() + 400)
        }

        fun repetition() {
            profile.goals.indices.forEach(::visit)
            move(profile.start)
            hold(1_000)
        }

        /** Out of the start position toward the first position that is elsewhere, and back. */
        fun partial() {
            val target = profile.goals.first { (it.state.skeleton(side).wrist - profile.start.skeleton(side).wrist).length() > 0.3 }
            for (goal in profile.goals.takeWhile { it !== target }) {
                move(goal.state)
                hold((goal.holdS * 1000).toLong() + 400)
            }
            move(between(state, target.state, 0.6))
            move(profile.start)
            hold(1_000)
        }

        val outcomes get() = evaluator.attempts.map { it.outcome }
    }

    private fun pose(
        plane: Double,
        elevation: Double,
        elbow: Double,
    ) = JointPose(plane, elevation, 0.0, elbow, 0.0).state(Side.RIGHT)

    @Test
    fun everyProfileCountsCompleteRepetitionsOnBothArms() {
        for (key in keys) {
            for (side in Side.entries) {
                val d = Drive(key, side)
                d.begin()
                repeat(3) { d.repetition() }
                assertEquals(List(3) { Outcome.COMPLETE }, d.outcomes, "$key $side ${d.evaluator.attempts.map { it.reasons }}")
            }
        }
    }

    @Test
    fun everyProfileCallsAPartialMovementIncomplete() {
        for (key in keys) {
            val d = Drive(key)
            d.begin()
            d.partial()
            assertEquals(listOf(Outcome.INCOMPLETE), d.outcomes, "$key ${d.evaluator.attempts.map { it.reasons }}")
        }
    }

    @Test
    fun everyProfileCallsAWrongDirectionIncorrect() {
        for (key in keys) {
            val d = Drive(key)
            d.begin()
            // Straight up behind and out: on no prescribed path.
            d.move(pose(-40.0, 150.0, 5.0), 1_200)
            d.evaluator.stop(d.ms, SessionEnd.STOPPED)
            assertEquals(listOf(Outcome.INCORRECT), d.outcomes, "$key ${d.evaluator.attempts.map { it.reasons }}")
        }
    }

    @Test
    fun noMovementIsNoAttempt() {
        for (key in keys) {
            val d = Drive(key)
            d.hold(20_000)
            d.evaluator.stop(d.ms, SessionEnd.COMPLETED)
            assertTrue(d.outcomes.isEmpty(), key)
        }
    }

    @Test
    fun aMissingForearmIsUnassessableAndNeverScored() {
        for (key in keys) {
            val d = Drive(key)
            d.begin()
            d.forearm = false
            d.move(if (d.profile.start.skeleton(d.side).upperDir.z > 0.0) pose(90.0, 10.0, 20.0) else pose(45.0, 110.0, 20.0), 1_200)
            d.evaluator.stop(d.ms, SessionEnd.STOPPED)
            assertEquals(listOf(Outcome.UNASSESSABLE), d.outcomes, key)
            assertTrue(Reason.FOREARM_MISSING in d.evaluator.attempts.single().reasons, key)
        }
    }

    @Test
    fun aMissingUpperArmIsAGapNotAFailure() {
        for (key in keys) {
            val d = Drive(key)
            d.begin()
            val target = d.profile.goals.first { (it.state.skeleton(d.side).wrist - d.profile.start.skeleton(d.side).wrist).length() > 0.3 }
            d.move(between(d.profile.start, target.state, 0.7))
            if (!d.evaluator.isAttempting) continue
            // No upper arm: no poses at all for two seconds.
            d.ms += 2_000
            d.move(d.profile.start)
            d.hold(1_000)
            d.evaluator.stop(d.ms, SessionEnd.STOPPED)
            assertEquals(listOf(Outcome.UNASSESSABLE), d.outcomes, "$key ${d.evaluator.attempts.map { it.reasons }}")
        }
    }

    @Test
    fun repeatedCallbacksCountNothingTwice() {
        for (key in keys) {
            val d = Drive(key)
            d.begin()
            d.repetition()
            repeat(50) { d.evaluator.push(d.ms, d.sample()) }
            repeat(50) { d.evaluator.confirm(d.ms) }
            d.evaluator.stop(d.ms, SessionEnd.COMPLETED)
            d.evaluator.stop(d.ms, SessionEnd.STOPPED)
            assertEquals(listOf(Outcome.COMPLETE), d.outcomes, key)
        }
    }

    @Test
    fun aHoldSurvives249msAndNot250Or251() {
        for ((silence, kept) in listOf(249L to true, 250L to false, 251L to false)) {
            val d = Drive("task_elbow_flexion")
            d.begin()
            d.move(d.profile.goals[0].state)
            d.hold(300)
            val before = d.evaluator.heldS
            assertTrue(before in 0.2..0.7, "holding: $before")
            d.frame(after = silence)
            assertEquals(kept, d.evaluator.heldS > before, "$silence ms: held ${d.evaluator.heldS} after $before")
            if (!kept) assertEquals(0.0, d.evaluator.heldS)
        }
    }

    @Test
    fun aGapInAnUnfinishedAttemptIsUnassessableFrom250ms() {
        for ((silence, outcome) in listOf(249L to Outcome.INCOMPLETE, 250L to Outcome.UNASSESSABLE, 251L to Outcome.UNASSESSABLE)) {
            val d = Drive("task_shoulder_flexion")
            d.begin()
            d.move(between(d.profile.start, d.profile.goals[0].state, 0.6))
            d.frame(after = silence)
            d.move(d.profile.start)
            d.hold(1_000)
            assertEquals(listOf(outcome), d.outcomes, "$silence ms")
        }
    }

    /** EXP01A: the upper arm rises, the elbow angle does not change. That is not elbow flexion. */
    @Test
    fun raisingTheUpperArmIsNotElbowFlexion() {
        val d = Drive("task_elbow_flexion")
        d.begin()
        d.move(pose(90.0, 95.0, 70.0), 1_000)
        d.hold(2_000)
        d.move(d.profile.start)
        d.hold(1_000)
        assertEquals(0, d.evaluator.completeCount)
        assertEquals(listOf(Outcome.INCORRECT), d.outcomes)
        assertTrue(Reason.SHOULDER_MOVED in d.evaluator.attempts.single().reasons)
    }

    @Test
    fun anotherExerciseWithASimilarEndIsNotAccepted() {
        // Forward instead of out to the side, and the reverse.
        for ((key, other) in listOf("task_shoulder_abduction" to pose(90.0, 85.0, 10.0), "task_shoulder_flexion" to pose(5.0, 100.0, 15.0))) {
            val d = Drive(key)
            d.begin()
            d.move(other, 1_000)
            d.hold(1_500)
            d.evaluator.stop(d.ms, SessionEnd.STOPPED)
            assertEquals(listOf(Outcome.INCORRECT), d.outcomes, key)
        }
        // A straight-arm route to the top of D1 is not D1.
        val d = Drive("pnf_d1")
        d.begin()
        d.move(pose(0.0, 120.0, 0.0), 1_000)
        d.move(d.profile.goals.last().state, 1_000)
        d.evaluator.stop(d.ms, SessionEnd.STOPPED)
        assertEquals(listOf(Outcome.INCORRECT), d.outcomes)
        // Starting the other diagonal is told apart.
        val wrong = Drive("pnf_d1")
        val d2 = checkNotNull(profileFor("pnf_d2", Side.RIGHT))
        wrong.state = d2.start
        wrong.hold(1_000)
        wrong.move(d2.goals[1].state)
        wrong.evaluator.stop(wrong.ms, SessionEnd.STOPPED)
        assertTrue(Reason.OTHER_PATTERN in wrong.evaluator.attempts.single().reasons)
    }

    @Test
    fun anElbowBentWhileLiftingIsCompensation() {
        val d = Drive("task_shoulder_flexion")
        d.begin()
        d.move(pose(90.0, 100.0, 90.0), 1_000)
        d.evaluator.stop(d.ms, SessionEnd.STOPPED)
        assertTrue(Reason.ELBOW_BENT in d.evaluator.attempts.single().reasons)
    }

    @Test
    fun reversalsMustComeInOrder() {
        val d = Drive(Technique.T06.key)
        d.begin()
        d.visit(1)
        d.evaluator.stop(d.ms, SessionEnd.STOPPED)
        assertTrue(Reason.WRONG_SEQUENCE in d.evaluator.attempts.single().reasons)
    }

    @Test
    fun aHandsOnStepWithoutConfirmationStaysIncomplete() {
        val profile = checkNotNull(profileFor(Technique.T09.key, Side.RIGHT))
        val d = Drive(Technique.T09.key)
        d.begin()
        for (goal in profile.goals.take(2)) {
            val from = d.state
            for (i in 1..20) {
                d.state = between(from, goal.state, i / 20.0)
                d.ms += 40
                d.evaluator.push(d.ms, d.sample())
                if (d.evaluator.awaitingConfirmation && goal !== profile.goals[1]) d.evaluator.confirm(d.ms)
            }
            repeat(10) {
                d.ms += 40
                d.evaluator.push(d.ms, d.sample())
                if (d.evaluator.awaitingConfirmation && goal !== profile.goals[1]) d.evaluator.confirm(d.ms)
            }
        }
        d.evaluator.stop(d.ms, SessionEnd.STOPPED)
        assertEquals(listOf(Outcome.INCOMPLETE), d.outcomes)
        assertTrue(Reason.NOT_CONFIRMED in d.evaluator.attempts.single().reasons)
    }

    @Test
    fun painAndInterruptionDoNotCountTheOpenAttempt() {
        for (status in listOf(SessionEnd.PAIN, SessionEnd.INTERRUPTED)) {
            val d = Drive("task_shoulder_flexion")
            d.begin()
            d.repetition()
            d.move(between(d.profile.start, d.profile.goals[0].state, 0.6))
            d.evaluator.stop(d.ms, status)
            assertEquals(listOf(Outcome.COMPLETE), d.outcomes, status)
        }
    }

    @Test
    fun aPauseIsNeitherHeldNorASensorGap() {
        val d = Drive("task_shoulder_flexion")
        d.begin()
        d.move(between(d.profile.start, d.profile.goals[0].state, 0.6))
        d.evaluator.pause()
        d.ms += 60_000
        d.visit(0)
        d.visit(1)
        assertEquals(listOf(Outcome.COMPLETE), d.outcomes, d.evaluator.attempts.toString())
    }

    @Test
    fun anEstimatedHeadingCannotConfirmADirection() {
        val d = Drive("task_shoulder_abduction", headingMeasured = false)
        d.begin()
        d.repetition()
        assertEquals(listOf(Outcome.UNASSESSABLE), d.outcomes)
        assertTrue(Reason.HEADING_UNKNOWN in d.evaluator.attempts.single().reasons)
    }

    @Test
    fun replicationLoweringAndDriftAreReported() {
        val dial = Drive(Technique.T05.key)
        dial.begin()
        dial.repetition()
        assertTrue(dial.evaluator.attempts.single().reproductionErrorDeg!! < 5.0)
        val cup = Drive(Technique.T04.key)
        cup.begin()
        cup.repetition()
        assertTrue(cup.evaluator.attempts.single().loweringS!! > 1.0)
        val tray = Drive(Technique.T07.key)
        tray.begin()
        tray.repetition()
        assertTrue(tray.evaluator.attempts.single().driftArmLengths!! < 0.16)
    }

    @Test
    fun gamesWithoutRepetitionsHaveNoProfile() {
        assertNull(profileFor("apple_trace", Side.RIGHT))
        assertNull(profileFor("supine_lift", Side.RIGHT))
    }

    @Test
    fun outcomesAreStoredBesideTheRecordingAndReadBackByThoseAllowed() {
        val store = DemoSessionStore(folder.root)
        val d = Drive("pnf_d1")
        d.begin()
        d.repetition()
        d.partial()
        val saved =
            SessionEvaluation(
                sessionId = "s1", patientId = DemoIds.PATIENT_B, exerciseKey = "pnf_d1", title = "D1", planId = "p", planVersion = 2,
                side = "right", startedAt = "2027-01-01T10:00:00Z", origin = SessionEvaluation.USER, source = "simulator",
                sets = 2, reps = 5, status = SessionEnd.STOPPED, attempts = d.evaluator.attempts,
            )
        store.saveEvaluation(saved)
        val assigned = setOf(DemoIds.PATIENT_A, DemoIds.PATIENT_B)
        val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true, assigned = assigned)
        val own = DemoViewer(DemoIds.PATIENT_USER_B, isPhysio = false, ownPatient = DemoIds.PATIENT_B)
        val other = DemoViewer(DemoIds.PATIENT_USER_A, isPhysio = false)
        assertEquals(saved, store.evaluations(physio, DemoIds.PATIENT_B).single())
        assertEquals(saved, store.evaluations(own, DemoIds.PATIENT_B).single())
        assertTrue(store.evaluations(other, DemoIds.PATIENT_B).isEmpty())
        assertTrue(store.evaluations(physio, DemoIds.PATIENT_A).isEmpty())
        assertEquals(1, saved.complete)
        assertEquals(9, saved.remaining)
        assertEquals(saved.attempts.size, Outcome.entries.sumOf(saved::count))
    }
}

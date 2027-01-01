package com.kinetism.app.demo

import com.kinetism.app.ui.demo.planItems
import com.kinetism.app.ui.demo.programmeProblem
import com.kinetism.app.ui.games.SIM_MAX_REACH
import com.kinetism.app.ui.games.SIM_MIN_REACH
import com.kinetism.domain.clinical.Side
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoRulesTest {
    @Test
    fun goalsMapToTheSuppliedTechniques() {
        val expected =
            mapOf(
                Goal.MOTION_INITIATION to "T01 T02",
                Goal.LEARNING_MOTION to "T01 T02 T03 T04 T05",
                Goal.CHANGING_SPEED to "T01 T02 T03 T06",
                Goal.STRENGTH to "T02 T03 T04 T06 T07",
                Goal.STABILITY to "T04 T06 T07",
                Goal.COORDINATION to "T01 T02 T03 T04 T05 T06 T07",
                Goal.ENDURANCE to "T02 T03 T06 T07",
                Goal.RANGE_OF_MOTION to "T02 T03 T06 T07 T08 T09",
                Goal.RELAXATION to "T01 T07 T08",
                Goal.PAIN_REDUCTION to "T06 T07 T08",
            )
        assertEquals(expected, Goal.entries.associateWith { g -> g.techniques.joinToString(" ") { it.code } })
    }

    @Test
    fun candidatesSayWhyAndNeedAnEntry() {
        assertTrue(recommend(emptyMap(), emptySet(), emptySet()).isEmpty())
        val list = recommend(mapOf("shoulder_flexion" to "3-"), setOf(Impairment.INSTABILITY), emptySet())
        assertEquals(listOf(Technique.T04.key, Technique.T06.key, Technique.T07.key, "task_shoulder_flexion"), list.map { it.exerciseKey })
        assertTrue(list.all { it.reasons.isNotEmpty() })
        assertFalse(list.any { "Contract-Hold" in it.title })
    }

    @Test
    fun everyTechniqueAndMovementHasATaskWithinReach() {
        for (t in Technique.entries) assertNotNull(FunctionalTasks.byKey(t.key), t.code)
        for (m in AssessedMovement.entries) assertNotNull(FunctionalTasks.forMovement(m), m.key)
        for (task in FunctionalTasks.all) {
            for (side in Side.entries) {
                for (step in task.steps) {
                    val d = step.target(side).length()
                    assertTrue(d >= SIM_MIN_REACH && d <= SIM_MAX_REACH + 0.01, "${task.key}: ${step.cue} at $d")
                }
            }
        }
    }

    @Test
    fun aProgrammeKeepsTheDoseAndHandsOnWorkNeedsSomeone() {
        assertNotNull(programmeProblem(emptyList()))
        val dose = Dose(Technique.T08.key, sets = 2, reps = 4, holdS = 6, supervision = Dose.INDEPENDENT)
        assertNotNull(programmeProblem(listOf(dose)))
        assertNull(programmeProblem(listOf(dose.copy(supervision = Dose.SUPERVISED))))
        val row = planItems(listOf(dose.copy(assistance = "passive"))).single()
        assertEquals(listOf(2, 4, 6), listOf(row.prescribedSets, row.prescribedReps, row.prescribedDurationS))
        assertTrue(row.caregiverRequired)
    }

    @Test
    fun aMissingWristNeverCounts() {
        val run = TaskRun(FunctionalTasks.byKey(Technique.T06.key)!!, Side.RIGHT, reps = 1)
        repeat(100) { assertTrue(run.update(null, 1.0).isEmpty()) }
        assertEquals(0, run.stepIndex)
        assertEquals(0, run.repsDone)
    }

    @Test
    fun handsOnStepsWaitForThePhysiotherapist() {
        val task = FunctionalTasks.byKey(Technique.T08.key)!!
        val run = TaskRun(task, Side.RIGHT, reps = 1)
        assertTrue(run.confirm().isEmpty(), "nothing to confirm before the position is reached")
        var guard = 0
        var confirmations = 0
        while (!run.finished && guard++ < 1000) {
            run.update(run.step.target(Side.RIGHT), 1.0)
            if (run.awaitingConfirmation) {
                val index = run.stepIndex
                repeat(20) { run.update(run.step.target(Side.RIGHT), 1.0) }
                assertEquals(index, run.stepIndex, "the sensors alone never pass a hands-on step")
                run.confirm()
                confirmations++
            }
        }
        assertTrue(run.finished)
        assertEquals(task.steps.count { it.confirm != null }, confirmations)
    }
}

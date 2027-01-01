package com.kinetism.app.demo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AnalyticsTest {
    private fun session(
        reps: Int,
        vararg outcomes: Outcome,
    ) = SessionEvaluation(
        sessionId = "s",
        patientId = "p",
        exerciseKey = "pnf_d1",
        title = "D1",
        planId = null,
        planVersion = null,
        side = "right",
        startedAt = "2026-01-01T00:00:00Z",
        origin = SessionEvaluation.USER,
        source = "simulator",
        sets = 1,
        reps = reps,
        status = SessionEnd.COMPLETED,
        attempts = outcomes.mapIndexed { i, o -> Attempt(i + 1, 1, o, emptyList(), 0, 1) },
    )

    @Test
    fun completionLeavesOutWhatCouldNotBeJudged() {
        val t = totals(listOf(session(4, Outcome.COMPLETE, Outcome.INCOMPLETE, Outcome.INCORRECT, Outcome.UNASSESSABLE)))
        assertEquals(4, t.attempts)
        assertEquals(33, t.completionPercent)
        assertEquals(25, t.adherencePercent)
        assertEquals(25, t.unassessablePercent)
        assertEquals(3, t.remaining)
    }

    @Test
    fun retriesAndExtraRepetitionsDoNotRaiseAdherencePastTheDose() {
        val t = totals(listOf(session(1, Outcome.INCOMPLETE, Outcome.COMPLETE, Outcome.COMPLETE), session(2)))
        assertEquals(3, t.prescribed)
        assertEquals(2, t.remaining)
        assertEquals(33, t.adherencePercent)
    }

    @Test
    fun nothingToJudgeIsUnavailableNotZero() {
        assertNull(totals(listOf(session(3, Outcome.UNASSESSABLE))).completionPercent)
        val empty = totals(emptyList())
        assertNull(empty.completionPercent)
        assertNull(empty.adherencePercent)
        assertNull(empty.unassessablePercent)
    }
}

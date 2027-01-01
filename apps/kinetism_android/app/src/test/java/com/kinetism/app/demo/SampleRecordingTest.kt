package com.kinetism.app.demo

import com.kinetism.data.demo.DemoIds
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals

class SampleRecordingTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true)

    /** complete, incomplete, incorrect, unassessable. */
    private fun counts(e: SessionEvaluation) = Outcome.entries.map(e::count)

    @Test
    fun theSamplesClassifyAsDesignedAndAreSeededOnce() {
        val store = DemoSessionStore(folder.root)
        assertEquals(4, seedSamples(store, folder.root, onlyFirstTime = true))
        assertEquals(0, seedSamples(store, folder.root, onlyFirstTime = true))
        assertEquals(0, seedSamples(store, folder.root))
        val found = store.evaluations(physio, DemoIds.PATIENT_A).associateBy { it.sessionId }
        val detail = found.values.joinToString("\n") { e -> "${e.sessionId} ${counts(e)} ${e.attempts.map { it.outcome to it.reasons }}" }
        assertEquals(listOf(6, 3, 1, 0), counts(found.getValue("sample-d1-flexion")), detail)
        assertEquals(listOf(8, 1, 1, 0), counts(found.getValue("sample-d2-flexion")), detail)
        assertEquals(listOf(9, 1, 0, 0), counts(found.getValue("sample-cup")), detail)
        assertEquals(listOf(3, 0, 0, 1), counts(found.getValue("sample-sensor-gap")), detail)
        val gap = store.session(physio, DemoIds.PATIENT_A, "sample-sensor-gap")!!
        assertEquals(1, gap.gaps)
    }
}

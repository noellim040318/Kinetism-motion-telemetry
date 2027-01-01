package com.kinetism.app.demo

import com.kinetism.data.demo.DemoIds
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DemoStorageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true)
    private val patient = DemoViewer(DemoIds.PATIENT_USER_A, isPhysio = false)
    private val stranger = DemoViewer("someone-else", isPhysio = true)
    private val a = DemoIds.PATIENT_A

    private val assessment = TherapistAssessment(a, "2027-01-01T10:00:00Z", "right", mapOf("elbow_flexion" to "2+"))

    private fun header(id: String = "s1") = SessionHeader(id, a, "task_x", "Task", "task_x", 2, "right", "simulator", "2027-01-01T10:00:00Z", true, false)

    private fun pose(forearm: Boolean = true) = PoseSample(
        t = 0,
        upper = listOf(0.0, 0.0, -1.0),
        forearm = if (forearm) listOf(0.0, 1.0, 0.0) else null,
        palm = if (forearm) listOf(-1.0, 0.0, 0.0) else null,
    )

    private fun ms(value: Long) = value * 1_000_000L

    @Test
    fun onlyTheLinkedPhysiotherapistWritesAssessmentsAndPlans() {
        val records = DemoRecords(File(folder.root, "records.json"))
        for (other in listOf(patient, stranger)) {
            assertFailsWith<SecurityException> { records.saveAssessment(other, assessment) }
            assertFailsWith<SecurityException> { records.saveDraft(other, a, listOf(Dose("pnf_d1"))) }
            assertFailsWith<SecurityException> { records.approved(other, a, "plan", listOf(Dose("pnf_d1"))) }
        }
        records.saveAssessment(physio, assessment)
        records.saveDraft(physio, a, listOf(Dose("pnf_d1", reps = 7)))
        assertTrue(records.draft(patient, a).isEmpty(), "a draft is not the patient's to see")
        records.approved(physio, a, "plan", listOf(Dose("pnf_d1", reps = 7)))
        // A new instance is a restarted app.
        val again = DemoRecords(File(folder.root, "records.json"))
        assertEquals(mapOf("elbow_flexion" to "2+"), again.assessments(physio, a).single().grades)
        assertEquals(7, again.dose("plan", "pnf_d1")?.reps)
        assertTrue(again.assessments(stranger, a).isEmpty())
    }

    @Test
    fun aGradeOutsideTheConventionIsRefused() {
        val records = DemoRecords(File(folder.root, "records.json"))
        assertFailsWith<IllegalArgumentException> { records.saveAssessment(physio, assessment.copy(grades = mapOf("elbow_flexion" to "5+"))) }
    }

    @Test
    fun aSessionSurvivesAndOnlyItsPhysiotherapistReadsIt() {
        val store = DemoSessionStore(folder.root)
        val recorder = store.begin(header(), 0)
        recorder.sample(ms(100), pose())
        recorder.mark(ms(150), "rep", "Repetition 1")
        recorder.sample(ms(200), pose(forearm = false))
        recorder.finish(ms(300), SessionEnd.COMPLETED, 1, 1)
        val saved = DemoSessionStore(folder.root).sessions(physio, a).single()
        assertEquals(SessionEnd.COMPLETED, saved.status)
        assertEquals(listOf(100L, 200L), saved.samples.map { it.t })
        assertTrue(saved.forearmEverMissing)
        assertNull(Replay(saved).elbowDeg(saved.samples[1]))
        assertEquals(90.0, Replay(saved).elbowDeg(saved.samples[0])!!, 0.001)
        for (other in listOf(patient, stranger)) assertTrue(store.sessions(other, a).isEmpty())
        assertNull(store.session(patient, a, "s1"))
    }

    @Test
    fun aSessionWithoutItsEndIsInterruptedEvenWithACutLine() {
        val store = DemoSessionStore(folder.root)
        store.begin(header(), 0).apply {
            sample(ms(10), pose())
            close()
        }
        File(folder.root, "s1.jsonl").appendText("{\"pose\":{\"t\":2")
        val saved = store.sessions(physio, a).single()
        assertEquals(SessionEnd.INTERRUPTED, saved.status)
        assertEquals(1, saved.samples.size)
    }

    @Test
    fun replayHoldsAPoseFor249MillisecondsNotFor250() {
        val store = DemoSessionStore(folder.root)
        store.begin(header(), 0).apply {
            sample(ms(1000), pose())
            sample(ms(2000), pose())
            finish(ms(2500), SessionEnd.STOPPED, 0, 1)
        }
        val replay = Replay(store.sessions(physio, a).single())
        assertNull(replay.sampleAt(999))
        assertNotNull(replay.sampleAt(1249))
        assertNull(replay.sampleAt(1250))
        assertNull(replay.sampleAt(1251))
        assertEquals(1000L, replay.sampleAt(1100)?.t, "the recorded pose, not one in between")
        assertEquals(2000L, replay.step(1000, forward = true))
        assertEquals(1000L, replay.step(2000, forward = false))
        assertEquals(1, replay.session.gaps)
    }
}

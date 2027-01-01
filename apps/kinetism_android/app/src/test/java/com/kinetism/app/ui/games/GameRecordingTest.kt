package com.kinetism.app.ui.games

import com.kinetism.app.demo.DemoRecording
import com.kinetism.app.demo.DemoSessionStore
import com.kinetism.app.demo.DemoViewer
import com.kinetism.app.demo.SessionEnd
import com.kinetism.app.demo.SessionHeader
import com.kinetism.data.demo.DemoIds
import com.kinetism.domain.model.GameLevel
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The existing games record the measured movement of a demo round, and how it ended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GameRecordingTest : GameRig() {
    @get:Rule
    val folder = TemporaryFolder()

    private val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true)

    private fun recorded(round: Round): DemoSessionStore {
        val store = DemoSessionStore(folder.root)
        var n = 0
        checkNotNull(round.session.env).record = { _, _ ->
            val id = "r${n++}"
            val header = SessionHeader(id, DemoIds.PATIENT_A, "supine_lift", "Supine lift", "supine_lift", 1, "right", "simulator", "2027-01-01T10:00:0${n}Z", true, false)
            DemoRecording(store.begin(header, now), { now })
        }
        round.session.playAgain()
        return store
    }

    @Test
    fun aCompletedRoundKeepsItsTrajectory() {
        val round = Round(GameLevel.SUPINE)
        val store = recorded(round)
        round.until { session.result != null }
        val session = store.sessions(physio, DemoIds.PATIENT_A).single()
        assertEquals(SessionEnd.COMPLETED, session.status)
        assertTrue(session.samples.size > 20)
        assertTrue(session.samples.map { it.upper }.distinct().size > 5, "the movement, not one pose")
        assertEquals(listOf("Repetition 1"), session.marks.filter { it.kind == "rep" }.map { it.label })
    }

    @Test
    fun stoppingForPainIsKeptAsSuch() {
        val round = Round(GameLevel.SUPINE)
        val store = recorded(round)
        round.play(5.0)
        round.session.stopForPain()
        assertEquals(SessionEnd.PAIN, store.sessions(physio, DemoIds.PATIENT_A).single().status)
    }
}

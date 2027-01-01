package com.kinetism.app.ui.settings

import com.kinetism.app.ui.auth.demoIntroText
import com.kinetism.app.ui.games.savedRoundText
import com.kinetism.app.ui.session.AttemptMeasure
import com.kinetism.app.ui.session.SessionAttempt
import com.kinetism.app.ui.session.attemptSaveText
import com.kinetism.app.ui.session.gradeAttempt
import com.kinetism.domain.clinical.Anthropometrics
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the app claims about where data goes, and the build rules that keep recordings off the network. */
class DataRoutingTextTest {
    @Test
    fun theDemoNeverClaimsAnUpload() {
        for (text in listOf(syncText(isDemo = true, pending = 0), syncText(isDemo = true, pending = 2))) {
            assertTrue("Nothing is sent" in text)
            assertFalse("upload" in text)
        }
        assertEquals("Saved in this demo only, not sent", savedRoundText(isDemo = true))
    }

    @Test
    fun anAccountIsToldOnlyWhatTheQueueShows() {
        assertEquals("No game or arm-check results are waiting to upload.", syncText(isDemo = false, pending = 0))
        assertEquals("3 game or arm-check result(s) saved on this phone, waiting to upload.", syncText(isDemo = false, pending = 3))
        assertEquals("Saved on this phone for your physio", savedRoundText(isDemo = false))
    }

    @Test
    fun aDemoArmCheckIsNotReportedAsUploaded() {
        val measure = AttemptMeasure(Movement.ELBOW_FLEXION, Side.RIGHT, 90.0, peakPose = null, romDeg = 90.0, durationS = 1.0, arm = Anthropometrics())
        val attempt = SessionAttempt(1, "c", measure, gradeAttempt(measure), practice = false, saved = true, demo = true)
        for (queued in listOf(true, false)) {
            assertEquals("Saved in this demo only, not sent" to true, attemptSaveText(attempt, queued, refusedBecause = null))
        }
    }

    @Test
    fun theDemoSaysEngineeringFilesOutliveIt() {
        assertTrue("stay on this phone" in demoIntroText(engineeringAvailable = true))
        assertFalse("Engineering" in demoIntroText(engineeringAvailable = false))
    }

    /** Unit tests run in the module directory. */
    @Test
    fun theSyncingModuleCannotReachTheRecorderAndOnlyReportsCanBeShared() {
        val data = File("../core/data")
        assertFalse("core:sensor" in File(data, "build.gradle.kts").readText())
        val users = File(data, "src/main").walk().filter { it.extension == "kt" && "sensor.recording" in it.readText() }
        assertEquals(emptyList(), users.toList())
        val shared = File("src/main/res/xml/report_paths.xml").readText()
        assertEquals(1, Regex("<[a-z-]+-path").findAll(shared).count())
        assertTrue("<cache-path" in shared)
    }
}

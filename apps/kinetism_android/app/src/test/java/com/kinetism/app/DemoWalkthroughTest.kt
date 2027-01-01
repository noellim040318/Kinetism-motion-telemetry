package com.kinetism.app

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import com.kinetism.app.ui.patient.exerciseLines
import com.kinetism.app.ui.patient.mmtTestDoneToday
import com.kinetism.app.ui.patient.patientPlans
import com.kinetism.app.ui.patient.testResults
import com.kinetism.app.ui.patient.todayFlow
import com.kinetism.app.ui.physio.PatientFlags
import com.kinetism.app.ui.progress.shortDate
import com.kinetism.data.demo.DemoSeed
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Walks the demo as a patient and as a physiotherapist through the real activity,
 * navigation and screens (synthetic data, simulated sensor), and saves screenshots to
 * `app/build/screenshots/` for review and the README.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
open class DemoWalkthroughTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    /** Screenshot name suffix: the phone here is light, so Match phone shows White. */
    protected open val suffix = ""

    private fun shot(name: String) {
        val dir = File("build/screenshots").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "$name$suffix.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun waitForText(
        text: String,
        substring: Boolean = false,
    ) = compose.waitUntil(15_000) { compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }

    /** A sub-screen is open: its title is shown together with a Back button (home has none). */
    private fun waitForScreen(title: String) {
        waitForText(title)
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("Back").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(text: String) {
        compose
            .onAllNodesWithText(text)
            .onFirst()
            .performScrollTo()
            .performClick()
    }

    private fun back() {
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    /** A tab of the bottom bar, not the screen title of the same name. Tabs have no Back button. */
    private fun tab(label: String) {
        // The click action itself, not a touch: a touch leaves a pressed or focused state layer
        // on the tab under Robolectric, which would show in the screenshots.
        compose
            .onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    // The demo once all of it has synced, built from the same seed: what the screenshots show.
    private val world = DemoSeed.build(Instant.now())
    private val zone = ZoneId.systemDefault()
    private val siti = world.patients.first { it.patientCode == "SYN-001" }

    /** The demo's screens fill in as it syncs: wait until it is done, so both modes show the same. */
    private fun waitForSync() = compose.waitUntil(15_000) { compose.onAllNodesWithText("Syncing", substring = true).fetchSemanticsNodes().isEmpty() }

    @Test
    fun patientDemoWalksThroughTodayExercisesProgressAndMe() {
        waitForText("Try the demo")
        shot("01-welcome")
        tap("As a patient and caregiver")
        // Wait for the plan, today's rounds and today's MMT test, which arrive after the first frame.
        val today = LocalDate.now(zone)
        val plan = assertNotNull(patientPlans(world.plans.filter { it.patientId == siti.id }, Instant.now()).current)
        val lines = exerciseLines(plan, world.games.filter { it.patientId == siti.id }, today, zone)
        val tests = world.assessments.filter { it.patientId == siti.id }
        val side = siti.affectedSide?.let(Side::fromKey)
        val flow = todayFlow(mmtTestDoneToday(tests, side, today, zone), lines, massagesDone = emptySet())
        waitForText("${flow.done} of ${flow.total} done")
        val latest = assertNotNull(testResults(tests, Movement.SHOULDER_ABDUCTION, side, zone).lastOrNull())
        waitForText("Shoulder · ${shortDate(latest.day)}")
        waitForSync()
        // No demo banner: the demo looks like the real app; Me says it is the demo and leaves it.
        compose.onNodeWithText("DEMO", substring = true).assertDoesNotExist()
        shot("02-patient-home")

        tab("Exercises")
        // The plan's rows fill in once the plan and today's rounds are read.
        val firstExercise = lines.first().title
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription(firstExercise, substring = true).fetchSemanticsNodes().isNotEmpty() }
        waitForText("Today's plan")
        waitForText("Warm up & check")
        // No approval chip, end date or caregiver marker on the tab.
        for (gone in listOf("Approved", "Valid until", "Caregiver")) {
            assertTrue(compose.onAllNodesWithText(gone, substring = true).fetchSemanticsNodes().isEmpty(), "\"$gone\" is not on Exercises")
        }
        shot("03-patient-plan")

        tab("Progress")
        waitForText("Shoulder lift")
        shot("04-patient-progress")

        tab("Me")
        waitForText("Demo mode:", substring = true)
        // The demo sends nothing, so it offers no sync and claims no upload.
        assertTrue(compose.onAllNodesWithText("Sync now").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithText("uploaded", substring = true).fetchSemanticsNodes().isEmpty())
        shot("05-patient-settings")
        compose.onAllNodesWithText("Demo mode:", substring = true).onFirst().performScrollTo()
        shot("05b-patient-sync")

        // The arm checks are small tiles on the Exercises tab. Measurement screens run a per-frame loop: drive the clock by hand.
        tab("Exercises")
        compose
            .onAllNodesWithContentDescription("Check the shoulder", substring = true)
            .onFirst()
            .performScrollTo()
        shot("03b-patient-arm-checks")
        compose.mainClock.autoAdvance = false
        compose.onAllNodesWithContentDescription("Check the shoulder", substring = true).onFirst().performClick()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitUntil(15_000) { compose.onAllNodesWithContentDescription("Step 1 of 3: Sensors").fetchSemanticsNodes().isNotEmpty() }
        shot("06-patient-assess")
    }

    @Test
    fun physioDemoReviewsPatientsPlansAndGrades() {
        waitForText("Try the demo")
        tap("As a physiotherapist")
        // The list fills in as the demo syncs: wait for the plan to review and for the days the
        // patient on track was active, which need the plans and the game rounds.
        val overview = PatientFlags.compute(siti, world.assessments, world.measurements, world.plans, world.games, Instant.now(), zone)
        assertTrue(overview.onTrack, "The demo's first patient is on track: her row shows her active days")
        waitForText("Plan to review")
        waitForText("${overview.activeDays7} of 7 days")
        waitForSync()
        shot("10-physio-patients")

        tap("Lim Wei Jie (demo)")
        waitForText("to confirm", substring = true)
        shot("11-physio-patient-detail")

        compose
            .onAllNodesWithText("to confirm", substring = true)
            .onFirst()
            .performScrollTo()
            .performClick()
        waitForText("Confirm grade", substring = true)
        shot("12-physio-confirm-grade")
        back()

        compose
            .onAllNodesWithText("to review", substring = true)
            .onFirst()
            .performScrollTo()
            .performClick()
        // One approval workflow: a plan to review opens in the patient's programme.
        waitForText("Requested by the patient, not approved")
        shot("13-physio-plan-review")
        back()
        back()

        compose.onNodeWithContentDescription("Add patient").performClick()
        waitForScreen("New patient")
        shot("14-physio-new-patient")
        back()

        tab("Inbox")
        // The tab's own label says "Inbox" too: wait for the screen's title as a second one.
        compose.waitUntil(15_000) { compose.onAllNodesWithText("Inbox").fetchSemanticsNodes().size >= 2 }
        shot("15-physio-inbox")
    }
}

package com.kinetism.app.demo

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.kinetism.app.MainActivity
import com.kinetism.data.demo.DemoBackend
import com.kinetism.data.demo.DemoIds
import com.kinetism.data.demo.DemoRole
import com.kinetism.data.demo.DemoWorldStore
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The physiotherapist demonstration from end to end through the real activity: assess,
 * approve, switch, exercise with the simulator, switch back, replay, and read it all again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
open class PhysioDemoWalkthroughTest {
    protected open val suffix = ""

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    /** The screens run per-frame loops and the simulator runs on real time: move both on. */
    private fun pump(times: Int = 10) = repeat(times) {
        Thread.sleep(50)
        compose.mainClock.advanceTimeBy(50)
    }

    private fun await(
        what: String,
        timeoutMs: Long = 60_000,
        condition: () -> Boolean,
    ) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() >= end) {
                shot("failed")
                error("Timed out waiting for $what")
            }
            pump(2)
        }
    }

    private fun has(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun described(text: String) = compose.onAllNodesWithContentDescription(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(text: String) = await(text) { has(text) }

    /** The node's own click action: works wherever it sits on a scrolling page. */
    private fun click(matcher: SemanticsMatcher) {
        await(matcher.description) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(matcher).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        // Longer than a screen transition: the next tap must not land on the screen being left.
        pump(18)
    }

    private fun tap(text: String) = click((hasText(text, substring = true) or hasContentDescription(text, substring = true)) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))

    private fun press(description: String) = click(hasContentDescription(description, substring = true) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))

    /** Steps the first exercise's [label] down until it reads [to]. */
    private fun lower(
        label: String,
        to: Int,
    ) {
        var presses = 0
        while (!has("$label: $to")) {
            check(presses++ < 40) { "$label never reached $to" }
            press("Less $label for Lift the cup")
        }
    }

    private fun tab(label: String) = click(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))

    private fun back() {
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        pump(18)
    }

    private fun scrollDown(by: Float) {
        compose.onAllNodes(hasScrollAction()).onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, by) }
        pump()
    }

    private fun shot(name: String) {
        val dir = File("build/screenshots").apply { mkdirs() }
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        FileOutputStream(File(dir, "demo-$name$suffix.png")).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun samplesProgressAndSeveralPatients() {
        waitFor("Try the demo")
        compose.mainClock.autoAdvance = false
        tap("As a physiotherapist")
        // Playable before anything has been done on this phone.
        tap("Siti Aminah (demo)")
        tap("Exercise history and replay")
        waitFor("6 complete · 3 incomplete · 1 incorrect")
        assertTrue(has(SAMPLE_LABEL))
        shot("7-history")
        tap("6 complete · 3 incomplete · 1 incorrect")
        waitFor("Previous frame")
        tap("· Incorrect ·")
        waitFor("Incorrect. The arm left the prescribed path.")
        shot("8-replay-incorrect")
        back()
        back()

        tap("Exercise progress")
        waitFor("Sample data: simulated")
        for (total in listOf("34", "26")) assertTrue(has(total), total)
        shot("9-progress")
        scrollDown(2000f)
        shot("9-chart")
        press("D2 flexion,")
        waitFor("Prescribed")
        shot("10-session")
        tap("· Incomplete ·")
        waitFor("Previous frame")
        assertTrue(has("Incomplete."))
        back()
        back()
        back()
        back()

        // A second patient, whose request is answered through the same workflow.
        tap("Lim Wei Jie (demo)")
        tap("Assessment and programme")
        waitFor("Requested by the patient, not approved")
        press("Shoulder abduction grade 3+")
        tap("Save assessment and suggest exercises")
        tap("Add an exercise by hand")
        tap("Lift the cup")
        tap("Approve programme")
        tap("Yes, approve")
        waitFor("Programme approved.")
        back()
        waitFor("Your latest grades")
        tap("Open as this patient (demo)")
        waitFor("Lim")
        tab("Exercises")
        await("the programme") { described("Lift the cup") || has("Lift the cup") }
        tab("Me")
        tap("Switch to physiotherapist demo")

        // A third, who has never had a login.
        tap("Rajesh Kumar (demo)")
        tap("Assessment and programme")
        tap("Add an exercise by hand")
        tap("Book to the shelf")
        tap("Approve programme")
        tap("Yes, approve")
        waitFor("Programme approved.")
        back()
        tap("Open as this patient (demo)")
        waitFor("Rajesh")
        tab("Exercises")
        await("the programme") { described("Book to the shelf") || has("Book to the shelf") }
        assertTrue(!has("Lift the cup") && !described("Lift the cup"), "another patient's programme")

        val directory = File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "physio_demo")
        val all = setOf(DemoIds.PATIENT_A, DemoIds.PATIENT_B, DemoIds.PATIENT_C)
        val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true, assigned = all)
        val records = DemoRecords(File(directory, "records.json"))
        assertEquals("3+", records.assessments(physio, DemoIds.PATIENT_B).single().grades["shoulder_abduction"])
        assertTrue(records.assessments(physio, DemoIds.PATIENT_C).isEmpty())
        assertTrue(records.assessments(physio, DemoIds.PATIENT_A).isEmpty())
        val sessions = DemoSessionStore(File(directory, "sessions"))
        assertTrue(sessions.evaluations(physio, DemoIds.PATIENT_B).isEmpty())
        runBlocking {
            val plans = DemoBackend(DemoRole.PHYSIO, store = DemoWorldStore(File(directory, "world.json"))).fetchPlans()
            fun approved(id: String) = plans.single { it.patientId == id && it.status == "approved" }.items.map { it.exerciseKey }
            assertEquals(listOf("technique_combination_of_isotonics"), approved(DemoIds.PATIENT_B))
            assertEquals(listOf("task_shoulder_flexion"), approved(DemoIds.PATIENT_C))
            assertEquals(4, approved(DemoIds.PATIENT_A).size, "watching replays changes no programme")
        }
    }

    @Test
    fun theWholeDemonstration() {
        waitFor("Try the demo")
        compose.mainClock.autoAdvance = false
        tap("As a physiotherapist")
        tap("Siti Aminah (demo)")
        tap("Assessment and programme")
        waitFor("Your MMT grades")
        press("Shoulder abduction grade 3-")
        press("Elbow flexion grade 2+")
        tap("Weakness")
        tap("Save assessment and suggest exercises")
        waitFor("Nothing is selected for you")
        tap("T04 Combination of isotonics")
        tap("T07 Rhythmic stabilization")
        lower("Repetitions", 1)
        lower("Hold (s)", 1)
        lower("Rest (s)", 0)
        shot("1-programme")
        tap("Approve programme")
        tap("Yes, approve")
        waitFor("Programme approved.")
        back()
        back()
        tab("Settings")
        tap("Switch to patient demo")

        waitFor("Today's exercise flow")
        tab("Exercises")
        tap("Lift the cup")
        waitFor("Demonstration.")
        shot("2-demonstration")
        tap("Use the simulator (demo)")
        waitFor("SIMULATOR ready")
        await("fresh data") { !has("No live sensor data.") }
        tap("Start")
        tap("Move the simulator automatically")
        pump(20)
        shot("3-activity")
        waitFor("Done: 1 repetitions")
        back()
        tab("Me")
        tap("Switch to physiotherapist demo")

        tap("Siti Aminah (demo)")
        tap("Exercise history and replay")
        waitFor("Completed")
        tap("Lift the cup")
        waitFor("Previous frame")
        shot("4-replay-start")
        tap("Play")
        pump(30)
        tap("Pause")
        compose
            .onAllNodes(hasContentDescription("Timeline"))
            .onFirst()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        pump()
        tap("Next frame")
        tap("Previous frame")
        tap("0.25x")
        shot("5-replay-middle")
        scrollDown(1500f)
        shot("6-replay-details")
        assertTrue(has("Attempt 1 · Complete"))

        // A restarted application reads everything from the files again.
        val directory = File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "physio_demo")
        val physio = DemoViewer(DemoIds.PHYSIO, isPhysio = true)
        val session = DemoSessionStore(File(directory, "sessions")).sessions(physio, DemoIds.PATIENT_A).single { it.header.id !in SAMPLE_IDS }
        val outcomes = DemoSessionStore(File(directory, "sessions")).evaluations(physio, DemoIds.PATIENT_A).single { !it.isSample }
        assertEquals(1, outcomes.complete, outcomes.attempts.toString())
        assertEquals(outcomes.sessionId, session.header.id)
        assertEquals(SessionEnd.COMPLETED, session.status)
        assertTrue(session.samples.size > 20, "the movement itself was recorded: ${session.samples.size}")
        assertTrue(session.samples.map { it.forearm }.distinct().size > 10)
        assertEquals("3-", DemoRecords(File(directory, "records.json")).assessments(physio, DemoIds.PATIENT_A).last().grades["shoulder_abduction"])
        runBlocking {
            val backend = DemoBackend(DemoRole.PATIENT, store = DemoWorldStore(File(directory, "world.json")))
            val plan = backend.fetchPlans().single { it.status == "approved" }
            assertEquals(listOf("technique_combination_of_isotonics", "technique_rhythmic_stabilization"), plan.items.map { it.exerciseKey })
            assertTrue(backend.fetchGameSessions().any { it.exerciseKey == "technique_combination_of_isotonics" })
        }
    }
}

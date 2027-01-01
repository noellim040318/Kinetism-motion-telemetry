package com.kinetism.data

import com.kinetism.data.backend.BackendException
import com.kinetism.data.demo.DemoBackend
import com.kinetism.data.demo.DemoIds
import com.kinetism.data.demo.DemoRole
import com.kinetism.data.demo.DemoWorldStore
import com.kinetism.data.model.PlanItemRow
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DemoWorldStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun anApprovedPlanSurvivesAccountSwitchingAndRestart() = runTest {
        val file = File(folder.root, "world.json")
        val store = DemoWorldStore(file)
        val physio = DemoBackend(DemoRole.PHYSIO, store = store)
        val item = PlanItemRow(exerciseKey = "technique_reversals", exerciseLevel = 0, assistanceMode = "active", prescribedReps = 3)
        val pending = physio.proposePlan(DemoIds.PATIENT_A, null, listOf(item))

        val patient = DemoBackend(DemoRole.PATIENT, store = store)
        assertFailsWith<BackendException> { patient.decidePlan(pending.id, "approved", null, null) }
        physio.decidePlan(pending.id, "approved", null, null)

        val restarted = DemoBackend(DemoRole.PATIENT, store = DemoWorldStore(file))
        assertEquals(listOf(pending.id), restarted.fetchPlans().filter { it.status == "approved" }.map { it.id })
    }

    @Test
    fun anUnreadableFileStartsTheDemoAgain() = runTest {
        val file = File(folder.root, "world.json").apply { writeText("not json") }
        val backend = DemoBackend(DemoRole.PATIENT, store = DemoWorldStore(file))
        assertEquals(1, backend.fetchPatients().size)
    }
}

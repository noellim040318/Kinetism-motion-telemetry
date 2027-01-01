package com.kinetism.app.demo

import com.kinetism.data.demo.DemoIds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** Who is asking, taken from the signed-in demo account. */
data class DemoViewer(
    val userId: String,
    val isPhysio: Boolean,
    /** The patients assigned to this physiotherapist in the demo. */
    val assigned: Set<String> = setOf(DemoIds.PATIENT_A),
    /** The patient record this patient login belongs to. */
    val ownPatient: String? = DemoIds.PATIENT_A.takeIf { userId == DemoIds.PATIENT_USER_A },
) {
    fun isLinkedPhysio(patientId: String): Boolean = isPhysio && userId == DemoIds.PHYSIO && patientId in assigned

    fun isThePatient(patientId: String): Boolean = !isPhysio && patientId == ownPatient

    /** Outcome counts and progress: the physiotherapist, or the patient for their own. */
    fun maySeeProgress(patientId: String): Boolean = isLinkedPhysio(patientId) || isThePatient(patientId)
}

/**
 * What the physiotherapist entered. There is deliberately no field for an automatic estimate:
 * nothing computed by the app is ever read into or written over these.
 */
@Serializable
data class TherapistAssessment(
    val patientId: String,
    val at: String,
    val affectedSide: String,
    /** Movement key to grade ("3-"). A movement that was not assessed has no entry. */
    val grades: Map<String, String>,
    val impairments: List<String> = emptyList(),
    val goals: List<String> = emptyList(),
    val notes: String = "",
)

@Serializable
data class Dose(
    val exerciseKey: String,
    val sets: Int = 1,
    val reps: Int = 5,
    val holdS: Int = 3,
    val restS: Int = 10,
    val timesPerWeek: Int = 3,
    val assistance: String = "active",
    val supervision: String = SUPERVISED,
) {
    companion object {
        const val SUPERVISED = "physiotherapist_present"
        const val CAREGIVER = "caregiver_present"
        const val INDEPENDENT = "independent"
    }
}

@Serializable
private data class Records(
    val assessments: List<TherapistAssessment> = emptyList(),
    val drafts: Map<String, List<Dose>> = emptyMap(),
    /** Dosing of each approved plan, by plan id (the plan rows have no place for all of it). */
    val approved: Map<String, List<Dose>> = emptyMap(),
)

/** The demo's local clinical records, in one file. Only the linked physiotherapist writes. */
class DemoRecords(
    private val file: File,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    private fun read(): Records = if (file.exists()) runCatching { json.decodeFromString(Records.serializer(), file.readText()) }.getOrDefault(Records()) else Records()

    private fun write(records: Records) {
        file.parentFile?.mkdirs()
        val temporary = File(file.path + ".tmp")
        temporary.writeText(json.encodeToString(Records.serializer(), records))
        if (!temporary.renameTo(file)) {
            file.delete()
            check(temporary.renameTo(file)) { "The demo records could not be saved." }
        }
    }

    private fun requirePhysio(
        viewer: DemoViewer,
        patientId: String,
    ) {
        if (!viewer.isLinkedPhysio(patientId)) throw SecurityException("Only the linked physiotherapist may do that.")
    }

    @Synchronized
    fun assessments(
        viewer: DemoViewer,
        patientId: String,
    ): List<TherapistAssessment> = if (viewer.isLinkedPhysio(patientId)) read().assessments.filter { it.patientId == patientId } else emptyList()

    @Synchronized
    fun saveAssessment(
        viewer: DemoViewer,
        assessment: TherapistAssessment,
    ) {
        requirePhysio(viewer, assessment.patientId)
        require(assessment.grades.values.all { it in CLINICIAN_GRADES }) { "Unknown grade." }
        val records = read()
        write(records.copy(assessments = records.assessments + assessment))
    }

    @Synchronized
    fun draft(
        viewer: DemoViewer,
        patientId: String,
    ): List<Dose> = if (viewer.isLinkedPhysio(patientId)) read().drafts[patientId].orEmpty() else emptyList()

    @Synchronized
    fun saveDraft(
        viewer: DemoViewer,
        patientId: String,
        doses: List<Dose>,
    ) {
        requirePhysio(viewer, patientId)
        val records = read()
        write(records.copy(drafts = records.drafts + (patientId to doses)))
    }

    /** The draft became the approved plan [planId]. */
    @Synchronized
    fun approved(
        viewer: DemoViewer,
        patientId: String,
        planId: String,
        doses: List<Dose>,
    ) {
        requirePhysio(viewer, patientId)
        val records = read()
        write(records.copy(approved = records.approved + (planId to doses), drafts = records.drafts - patientId))
    }

    @Synchronized
    fun dose(
        planId: String,
        exerciseKey: String,
    ): Dose? = read().approved[planId]?.firstOrNull { it.exerciseKey == exerciseKey }
}

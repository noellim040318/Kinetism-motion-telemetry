package com.kinetism.data.demo

import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.NotificationRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.PlanRow
import com.kinetism.data.model.ProfileRow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant

/**
 * The fictional demo world, kept in one file on this phone so that it survives switching
 * between the demo accounts and restarting the app. Synthetic records only; never sent
 * anywhere. One instance is shared by every [DemoBackend], so two accounts never write
 * over each other.
 */
class DemoWorldStore(
    private val file: File,
    private val clock: () -> Instant = Instant::now,
) {
    internal val lock = Mutex()

    internal val world: DemoWorld by lazy { load() ?: DemoSeed.build(clock()) }

    /** The patients assigned to [physioId]. */
    fun assignedTo(physioId: String): Set<String> = world.assignments.toList().filter { it.first == physioId }.map { it.second }.toSet()

    /** The patient record of the login [userId], or null. */
    fun patientOf(userId: String): String? = world.patients.toList().firstOrNull { it.userId == userId }?.id

    /**
     * The demo login of [patientId], made on first use for a patient who has none yet, so the
     * same phone can be handed to any demo patient. Null for a patient who does not exist.
     */
    fun loginFor(patientId: String): String? {
        val index = world.patients.indexOfFirst { it.id == patientId }
        if (index < 0) return null
        val patient = world.patients[index]
        patient.userId?.let { return it }
        val userId = DemoIds.uuid("user-$patientId")
        world.profiles += ProfileRow(userId, ProfileRow.ROLE_PATIENT, patient.fullName)
        world.patients[index] = patient.copy(userId = userId)
        save()
        return userId
    }

    /** Call while holding [lock]. Written to a temporary file first, so a crash never leaves half a world. */
    internal fun save() {
        val snapshot =
            with(world) {
                Snapshot(profiles, patients, assignments.map { listOf(it.first, it.second) }, assessments, measurements, plans, games, notifications)
            }
        file.parentFile?.mkdirs()
        val temporary = File(file.path + ".tmp")
        temporary.writeText(json.encodeToString(Snapshot.serializer(), snapshot))
        if (!temporary.renameTo(file)) {
            file.delete()
            check(temporary.renameTo(file)) { "The demo records could not be saved." }
        }
    }

    private fun load(): DemoWorld? {
        if (!file.exists()) return null
        return runCatching {
            val s = json.decodeFromString(Snapshot.serializer(), file.readText())
            DemoWorld(
                s.profiles.toMutableList(),
                s.patients.toMutableList(),
                s.assignments.map { it[0] to it[1] }.toMutableList(),
                s.assessments.toMutableList(),
                s.measurements.toMutableList(),
                s.plans.toMutableList(),
                s.games.toMutableList(),
                s.notifications.toMutableList(),
            )
        }.getOrElse {
            // Unreadable: kept aside for inspection, and the demo starts again from the seed.
            file.renameTo(File(file.path + ".unreadable"))
            null
        }
    }

    @Serializable
    private data class Snapshot(
        val profiles: List<ProfileRow>,
        val patients: List<PatientRow>,
        val assignments: List<List<String>>,
        val assessments: List<MmtAssessmentRow>,
        val measurements: List<MeasurementRow>,
        val plans: List<PlanRow>,
        val games: List<GameSessionRow>,
        val notifications: List<NotificationRow>,
    )

    private companion object {
        val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}

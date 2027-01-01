package com.kinetism.data.demo

import com.kinetism.data.backend.AuthState
import com.kinetism.data.backend.BackendException
import com.kinetism.data.backend.ClaimStatus
import com.kinetism.data.backend.KinetismBackend
import com.kinetism.data.backend.NewInvite
import com.kinetism.data.backend.PatientChanges
import com.kinetism.data.backend.SignUpResult
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.InviteRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.NewPatientRow
import com.kinetism.data.model.NotificationRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.model.PlanRow
import com.kinetism.data.model.ProfileRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.UUID

enum class DemoRole { PATIENT, PHYSIO }

/**
 * An in-memory stand-in for the Supabase server, used by the demo. It applies the same
 * rules as the database (visibility, plan versions and approval, grade confirmation,
 * game sessions only against approved items, notifications), so the demo exercises the
 * real app code. Nothing is persisted or sent anywhere.
 */
class DemoBackend(
    role: DemoRole,
    /** Keeps the fictional records between accounts and restarts; null: they live only as long as this backend. */
    private val store: DemoWorldStore? = null,
    /** Which demo patient the patient role is; null: the first. Needs a [store]. */
    patientId: String? = null,
    private val clock: () -> Instant = Instant::now,
) : KinetismBackend {
    override val isDemo: Boolean = true

    private val world = store?.world ?: DemoSeed.build(clock())
    private val lock = store?.lock ?: Mutex()
    private val inserted = MutableSharedFlow<NotificationRow>(extraBufferCapacity = 16)
    private val invites = mutableListOf<InviteRow>()

    private val userId =
        if (role == DemoRole.PHYSIO) {
            DemoIds.PHYSIO
        } else {
            patientId?.let { store?.loginFor(it) } ?: DemoIds.PATIENT_USER_A
        }
    private val state =
        MutableStateFlow<AuthState>(
            AuthState.SignedIn(userId, if (role == DemoRole.PHYSIO) "physio@demo.kinetism" else "patient@demo.kinetism", world.profiles.first { it.id == userId }, demo = true),
        )
    override val authState: StateFlow<AuthState> = state.asStateFlow()

    private suspend fun <T> mutate(block: () -> T): T = lock.withLock { block().also { store?.save() } }

    private val isPhysio get() = userId == DemoIds.PHYSIO

    private fun now() = clock().toString()

    private fun visible(patientId: String): Boolean = if (isPhysio) {
        world.assignments.any { it.first == userId && it.second == patientId }
    } else {
        world.patients.any { it.id == patientId && it.userId == userId }
    }

    private fun requirePhysioFor(patientId: String) {
        if (!isPhysio || !visible(patientId)) throw BackendException.Forbidden("You are not allowed to do that for this patient.")
    }

    override suspend fun signIn(
        email: String,
        password: String,
    ) = throw BackendException.Rejected("The demo does not use accounts.")

    override suspend fun signUp(
        email: String,
        password: String,
        fullName: String,
    ): SignUpResult = throw BackendException.Rejected("The demo does not use accounts.")

    override suspend fun signOut() {
        state.value = AuthState.SignedOut
    }

    override suspend fun fetchProfile(): ProfileRow = world.profiles.first { it.id == userId }

    override suspend fun fetchPatients(): List<PatientRow> = lock.withLock { world.patients.filter { visible(it.id) } }

    override suspend fun fetchAssessments(): List<MmtAssessmentRow> = lock.withLock { world.assessments.filter { visible(it.patientId) }.sortedByDescending { it.assessedAt } }

    override suspend fun fetchMeasurements(): List<MeasurementRow> = lock.withLock { world.measurements.filter { visible(it.patientId) }.sortedByDescending { it.recordedAt } }

    override suspend fun fetchPlans(): List<PlanRow> = lock.withLock { world.plans.filter { visible(it.patientId) }.sortedByDescending { it.createdAt } }

    override suspend fun fetchGameSessions(): List<GameSessionRow> = lock.withLock { world.games.filter { visible(it.patientId) }.sortedByDescending { it.recordedAt } }

    override suspend fun fetchNotifications(): List<NotificationRow> = lock.withLock { world.notifications.filter { it.recipientId == userId }.sortedByDescending { it.createdAt } }

    override suspend fun fetchInvites(): List<InviteRow> = lock.withLock { if (isPhysio) invites.filter { visible(it.patientId) } else emptyList() }

    override suspend fun upsertAssessment(row: MmtAssessmentRow): MmtAssessmentRow = mutate {
        if (!visible(row.patientId)) throw BackendException.Forbidden("You are not allowed to do that for this patient.")
        world.assessments.firstOrNull { it.clientId == row.clientId }?.let { return@mutate it }
        val stored = row.copy(id = UUID.randomUUID().toString(), status = MmtAssessmentRow.STATUS_PROVISIONAL, clinicalGrade = null, clinicalModifier = null, confirmedBy = null, confirmedAt = null, recordedBy = userId, createdAt = now())
        world.assessments += stored
        stored
    }

    override suspend fun insertMeasurement(row: MeasurementRow) = mutate {
        if (world.patients.none { it.id == row.patientId && it.userId == userId }) throw BackendException.Forbidden("Only the patient's own login records measurements.")
        if (world.measurements.none { it.clientId == row.clientId }) world.measurements += row.copy(id = UUID.randomUUID().toString())
    }

    override suspend fun insertGameSession(row: GameSessionRow) = mutate {
        if (!visible(row.patientId)) throw BackendException.Forbidden("You are not allowed to do that for this patient.")
        if (world.games.any { it.clientId == row.clientId }) return@mutate
        val now = clock()
        val item =
            world.plans
                .filter { it.patientId == row.patientId && it.status == "approved" && (it.validUntil == null || Instant.parse(it.validUntil).isAfter(now)) }
                .flatMap { it.items }
                .firstOrNull { it.id == row.planItemId }
                ?: throw BackendException.Rejected("This exercise is not part of a currently approved plan.")
        if (item.exerciseKey != row.exerciseKey || item.assistanceMode != row.assistanceMode) {
            throw BackendException.Rejected("session does not match the approved exercise")
        }
        world.games += row.copy(id = UUID.randomUUID().toString())
    }

    override suspend fun confirmAssessment(
        clientId: String,
        grade: Int,
        modifier: String?,
        notes: String?,
    ): MmtAssessmentRow = mutate {
        val index = world.assessments.indexOfFirst { it.clientId == clientId }
        if (index < 0) throw BackendException.Rejected("Assessment not found")
        val current = world.assessments[index]
        requirePhysioFor(current.patientId)
        require(grade in 0..5) { "grade must be 0..5" }
        val updated =
            current.copy(
                status = MmtAssessmentRow.STATUS_CONFIRMED,
                clinicalGrade = grade,
                clinicalModifier = modifier?.takeIf { grade in 2..4 },
                clinicianNotes = notes?.takeIf { it.isNotBlank() },
                confirmedBy = userId,
                confirmedAt = now(),
                exerciseLevel = DemoSeed.exerciseLevel(grade),
            )
        world.assessments[index] = updated
        updated
    }

    override suspend fun proposePlan(
        patientId: String,
        rationale: String?,
        items: List<PlanItemRow>,
    ): PlanRow {
        val plan =
            mutate {
                if (!visible(patientId)) throw BackendException.Forbidden("You are not allowed to do that for this patient.")
                if (items.isEmpty()) throw BackendException.Rejected("A plan needs at least one exercise")
                items.forEach { if (it.assistanceMode == "passive" && !it.caregiverRequired) throw BackendException.Rejected("A passive exercise needs a caregiver") }
                val id = UUID.randomUUID().toString()
                val version = (world.plans.filter { it.patientId == patientId }.maxOfOrNull { it.version } ?: 0) + 1
                val row =
                    PlanRow(
                        id = id,
                        patientId = patientId,
                        version = version,
                        status = "pending",
                        rationale = rationale,
                        proposedBy = userId,
                        createdAt = now(),
                        updatedAt = now(),
                        items = items.map { it.copy(id = UUID.randomUUID().toString(), planId = id) },
                    )
                world.plans += row
                row
            }
        world.assignments.filter { it.second == patientId }.forEach { notify(it.first, patientId, NotificationRow.TYPE_PLAN_PENDING, plan.id, null) }
        return plan
    }

    override suspend fun decidePlan(
        planId: String,
        status: String,
        notes: String?,
        validUntil: Instant?,
    ): PlanRow {
        val (decided, patientLogin) =
            mutate {
                val index = world.plans.indexOfFirst { it.id == planId }
                if (index < 0) throw BackendException.Rejected("Plan not found")
                val current = world.plans[index]
                requirePhysioFor(current.patientId)
                if (current.status != "pending" || status !in setOf("approved", "rejected", "changes_requested")) {
                    throw BackendException.Rejected("plan cannot go from ${current.status} to $status")
                }
                val now = clock()
                val approved = status == "approved"
                val updated =
                    current.copy(
                        status = status,
                        decidedBy = userId,
                        decidedAt = now.toString(),
                        decisionNotes = notes?.takeIf { it.isNotBlank() },
                        validFrom = if (approved) now.toString() else null,
                        validUntil = if (approved) (validUntil ?: now.plus(Duration.ofDays(90))).toString() else null,
                        updatedAt = now.toString(),
                    )
                world.plans[index] = updated
                if (approved) {
                    world.plans.replaceAll { if (it.patientId == current.patientId && it.status == "approved" && it.id != planId) it.copy(status = "expired") else it }
                }
                updated to world.patients.firstOrNull { it.id == current.patientId }?.userId
            }
        patientLogin?.let { notify(it, decided.patientId, NotificationRow.TYPE_APPROVAL_DECISION, decided.id, null) }
        return decided
    }

    override suspend fun createPatient(row: NewPatientRow): PatientRow = mutate {
        if (!isPhysio) throw BackendException.Forbidden("Only a physiotherapist registers patients.")
        if (world.patients.any { it.patientCode.equals(row.patientCode, ignoreCase = true) }) throw BackendException.Rejected("That is already used. Choose another.")
        val patient =
            PatientRow(
                id = UUID.randomUUID().toString(),
                patientCode = row.patientCode,
                fullName = row.fullName,
                affectedSide = row.affectedSide,
                bicepCm = row.bicepCm,
                forearmCm = row.forearmCm,
                armLengthCm = row.armLengthCm,
                clinicalNotes = row.clinicalNotes,
                createdBy = userId,
                createdAt = now(),
                updatedAt = now(),
            )
        world.patients += patient
        world.assignments += userId to patient.id
        patient
    }

    override suspend fun updatePatient(
        patientId: String,
        changes: PatientChanges,
    ): PatientRow = mutate {
        if (!visible(patientId)) throw BackendException.Forbidden("You are not allowed to change this patient.")
        if (changes.clinicalNotes != null && !isPhysio) throw BackendException.Forbidden("Only a physiotherapist edits clinical notes.")
        val index = world.patients.indexOfFirst { it.id == patientId }
        val p = world.patients[index]
        val updated =
            p.copy(
                fullName = changes.fullName ?: p.fullName,
                affectedSide = changes.affectedSide ?: p.affectedSide,
                bicepCm = changes.bicepCm ?: p.bicepCm,
                forearmCm = changes.forearmCm ?: p.forearmCm,
                armLengthCm = changes.armLengthCm ?: p.armLengthCm,
                clinicalNotes = changes.clinicalNotes ?: p.clinicalNotes,
                updatedAt = now(),
            )
        world.patients[index] = updated
        updated
    }

    override suspend fun createInvite(patientId: String): NewInvite = lock.withLock {
        requirePhysioFor(patientId)
        if (world.patients.first { it.id == patientId }.userId != null) throw BackendException.Rejected("this patient already has a login")
        invites.replaceAll { if (it.patientId == patientId && it.status == "active") it.copy(status = "revoked") else it }
        val bytes = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val code = bytes.joinToString("") { "%02X".format(it) }
        val expires = clock().plus(Duration.ofDays(7))
        invites += InviteRow(UUID.randomUUID().toString(), patientId, userId, now(), expires.toString(), "active")
        NewInvite(patientId, code, expires)
    }

    override suspend fun revokeInvite(patientId: String): Int = lock.withLock {
        requirePhysioFor(patientId)
        var count = 0
        invites.replaceAll {
            if (it.patientId == patientId && it.status == "active") {
                count++
                it.copy(status = "revoked")
            } else {
                it
            }
        }
        count
    }

    override suspend fun claimInvite(code: String): ClaimStatus = when {
        isPhysio -> ClaimStatus.NotAllowed
        else -> ClaimStatus.AlreadyLinked
    }

    override suspend fun sendReminder(
        recipientId: String,
        patientId: String,
        body: String,
    ) {
        lock.withLock { requirePhysioFor(patientId) }
        notify(recipientId, patientId, NotificationRow.TYPE_REMINDER, null, body.trim().take(1000))
    }

    override suspend fun markNotificationRead(id: String) {
        mutate { world.notifications.replaceAll { if (it.id == id && it.recipientId == userId) it.copy(readAt = now()) else it } }
    }

    override suspend fun registerPushToken(token: String) = Unit

    override fun notificationInserts(userId: String): Flow<NotificationRow> = inserted.filter { it.recipientId == userId }

    private suspend fun notify(
        recipient: String,
        patientId: String,
        type: String,
        relatedId: String?,
        body: String?,
    ) {
        val row =
            NotificationRow(
                id = UUID.randomUUID().toString(),
                recipientId = recipient,
                patientId = patientId,
                type = type,
                relatedTable = relatedId?.let { "exercise_plans" },
                relatedId = relatedId,
                body = body,
                createdAt = now(),
            )
        mutate { world.notifications += row }
        inserted.emit(row)
    }
}

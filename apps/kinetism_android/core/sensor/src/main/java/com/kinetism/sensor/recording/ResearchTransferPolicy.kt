package com.kinetism.sensor.recording

/** What a participant can allow, one by one. One permission never implies another. */
enum class ResearchPermission {
    RECORDING,
    EXPORT_TRANSFER,
    AI_TRAINING,
    COMMERCIAL_AI,
}

/**
 * An operation on recorded research data and the permissions it needs, all of them.
 *
 * Policy change (Task 2.3B): [COMMERCIAL_AI_DEVELOPMENT] needs both [ResearchPermission.AI_TRAINING]
 * and [ResearchPermission.COMMERCIAL_AI]. Commercial model training is a kind of AI training, so
 * consent to commercial use alone is not enough, and consent to training alone does not cover a
 * commercial purpose. Every other operation still needs exactly one permission.
 */
enum class ResearchOperation(
    val permissions: Set<ResearchPermission>,
) {
    RECORD_RESEARCH(setOf(ResearchPermission.RECORDING)),
    MANUAL_EXPORT(setOf(ResearchPermission.EXPORT_TRANSFER)),
    LOCAL_WIFI_TRANSFER(setOf(ResearchPermission.EXPORT_TRANSFER)),
    REMOTE_UPLOAD(setOf(ResearchPermission.EXPORT_TRANSFER)),
    AI_TRAINING(setOf(ResearchPermission.AI_TRAINING)),
    COMMERCIAL_AI_DEVELOPMENT(setOf(ResearchPermission.AI_TRAINING, ResearchPermission.COMMERCIAL_AI)),
}

/**
 * The authorization in force *now*, supplied by the caller at operation time (from a future
 * authorization service). Not stored in recording metadata.
 */
data class CurrentResearchAuthorization(
    val participantRef: ParticipantRef,
    val consentRef: OpaqueRef,
    val status: AuthorizationStatus,
    val permissions: Set<ResearchPermission> = emptySet(),
    val validFromUtcMillis: Long? = null,
    val expiresAtUtcMillis: Long? = null,
) {
    init {
        require(validFromUtcMillis == null || validFromUtcMillis >= 0) { "start of validity must not be negative" }
        require(expiresAtUtcMillis == null || expiresAtUtcMillis >= 0) { "expiry must not be negative" }
        require(validFromUtcMillis == null || expiresAtUtcMillis == null || expiresAtUtcMillis > validFromUtcMillis) { "expiry must follow the start of validity" }
    }
}

/** An explicit engineering policy for test data with no participant. */
data class EngineeringExportPolicy(
    val policyRef: OpaqueRef,
)

/** Marking an export must carry so artificial data cannot pass for clinical data. */
enum class ExportLabel {
    SYNTHETIC_DATA,
    ENGINEERING_TEST_DATA,
}

enum class DenyReason(
    val blockReason: BlockReason,
) {
    CLINICAL_CARE_NOT_RESEARCH_ELIGIBLE(BlockReason.NOT_RESEARCH_DATA),
    ARTIFICIAL_DATA_ENGINEERING_EXPORT_ONLY(BlockReason.NOT_RESEARCH_DATA),
    NOT_ENGINEERING_PURPOSE(BlockReason.POLICY),
    ENGINEERING_POLICY_REQUIRED(BlockReason.POLICY),
    NO_CURRENT_AUTHORIZATION(BlockReason.NOT_AUTHORIZED),
    AUTHORIZATION_NOT_GRANTED(BlockReason.NOT_AUTHORIZED),
    AUTHORIZATION_WITHDRAWN(BlockReason.WITHDRAWN),
    AUTHORIZATION_NOT_YET_VALID(BlockReason.NOT_AUTHORIZED),
    AUTHORIZATION_EXPIRED(BlockReason.NOT_AUTHORIZED),
    INSUFFICIENT_SCOPE(BlockReason.NOT_AUTHORIZED),
    PARTICIPANT_MISMATCH(BlockReason.NOT_AUTHORIZED),
}

sealed class PolicyDecision {
    /** [exportLabel] is non-null for artificial data and must appear on the export. */
    data class Allow(
        val operation: ResearchOperation,
        val exportLabel: ExportLabel? = null,
    ) : PolicyDecision()

    data class Deny(
        val reason: DenyReason,
    ) : PolicyDecision()

    val isAllowed: Boolean get() = this is Allow
}

data class ResearchOperationRequest(
    val metadata: RecordingMetadata,
    val operation: ResearchOperation,
    /** Time of the operation, UTC milliseconds. */
    val nowUtcMillis: Long,
    /** Authorization in force now. `null` means none is known. */
    val authorization: CurrentResearchAuthorization? = null,
    val engineeringPolicy: EngineeringExportPolicy? = null,
) {
    init {
        require(nowUtcMillis >= 0) { "current time must not be negative" }
    }
}

/**
 * Pure decision on whether a research operation may run on a recording. No state, no I/O.
 *
 * - ROUTINE_CLINICAL_CARE: always denied. Clinical care data is not research data; it enters
 *   research only through a new, separately authorized recording.
 * - SYNTHETIC: MANUAL_EXPORT only, purpose ENGINEERING, labelled [ExportLabel.SYNTHETIC_DATA].
 *   Never any transfer, training or commercial use.
 * - ENGINEERING_TEST: as synthetic, plus an explicit [EngineeringExportPolicy];
 *   labelled [ExportLabel.ENGINEERING_TEST_DATA].
 * - AUTHORIZED_RESEARCH: needs [CurrentResearchAuthorization] that is GRANTED, for the same
 *   participant, inside its validity window, with every permission the operation needs. The authorization
 *   stored in the recording metadata is ignored, and a completed recording gives no permission.
 */
object ResearchTransferPolicy {
    fun evaluate(request: ResearchOperationRequest): PolicyDecision = when (request.metadata.origin) {
        DataOrigin.ROUTINE_CLINICAL_CARE -> deny(DenyReason.CLINICAL_CARE_NOT_RESEARCH_ELIGIBLE)
        DataOrigin.SYNTHETIC -> artificial(request, ExportLabel.SYNTHETIC_DATA, needsPolicy = false)
        DataOrigin.ENGINEERING_TEST -> artificial(request, ExportLabel.ENGINEERING_TEST_DATA, needsPolicy = true)
        DataOrigin.AUTHORIZED_RESEARCH -> research(request)
    }

    private fun deny(reason: DenyReason) = PolicyDecision.Deny(reason)

    private fun artificial(
        request: ResearchOperationRequest,
        label: ExportLabel,
        needsPolicy: Boolean,
    ): PolicyDecision = when {
        request.operation != ResearchOperation.MANUAL_EXPORT -> deny(DenyReason.ARTIFICIAL_DATA_ENGINEERING_EXPORT_ONLY)
        request.metadata.purpose != RecordingPurpose.ENGINEERING -> deny(DenyReason.NOT_ENGINEERING_PURPOSE)
        needsPolicy && request.engineeringPolicy == null -> deny(DenyReason.ENGINEERING_POLICY_REQUIRED)
        else -> PolicyDecision.Allow(request.operation, label)
    }

    private fun research(request: ResearchOperationRequest): PolicyDecision {
        val auth = request.authorization ?: return deny(DenyReason.NO_CURRENT_AUTHORIZATION)
        val now = request.nowUtcMillis
        return when {
            auth.status == AuthorizationStatus.WITHDRAWN -> deny(DenyReason.AUTHORIZATION_WITHDRAWN)
            auth.status != AuthorizationStatus.GRANTED -> deny(DenyReason.AUTHORIZATION_NOT_GRANTED)
            auth.participantRef != request.metadata.participantRef -> deny(DenyReason.PARTICIPANT_MISMATCH)
            auth.validFromUtcMillis != null && now < auth.validFromUtcMillis -> deny(DenyReason.AUTHORIZATION_NOT_YET_VALID)
            auth.expiresAtUtcMillis != null && now >= auth.expiresAtUtcMillis -> deny(DenyReason.AUTHORIZATION_EXPIRED)
            !auth.permissions.containsAll(request.operation.permissions) -> deny(DenyReason.INSUFFICIENT_SCOPE)
            else -> PolicyDecision.Allow(request.operation)
        }
    }
}

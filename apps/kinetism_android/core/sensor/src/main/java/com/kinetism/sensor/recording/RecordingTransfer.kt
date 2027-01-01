package com.kinetism.sensor.recording

enum class TransferDestination {
    LOCAL_ONLY,
    MANUAL_EXPORT,
    LOCAL_WIFI,
    REMOTE_SERVER,
}

enum class TransferStatus {
    LOCAL_ONLY,
    PENDING_UPLOAD,
    UPLOADING,
    UPLOADED,
    VERIFIED,
    RETRY_PENDING,
    BLOCKED,
}

enum class UploadEligibility {
    NOT_ELIGIBLE,
    ELIGIBLE,
}

enum class BlockReason {
    NOT_AUTHORIZED,
    WITHDRAWN,
    NOT_RESEARCH_DATA,
    POLICY,
}

/** Where a recording may go and how far it got. Independent of [RecordingLifecycle]. Default: stays on the phone. */
data class RecordingTransfer(
    val destination: TransferDestination = TransferDestination.LOCAL_ONLY,
    val status: TransferStatus = TransferStatus.LOCAL_ONLY,
    val eligibility: UploadEligibility = UploadEligibility.NOT_ELIGIBLE,
    val attempts: Int = 0,
    val lastAttemptUtcMillis: Long? = null,
    val blockReason: BlockReason? = null,
) {
    init {
        require(status != TransferStatus.LOCAL_ONLY || destination == TransferDestination.LOCAL_ONLY) { "LOCAL_ONLY status needs the LOCAL_ONLY destination" }
        require(destination != TransferDestination.LOCAL_ONLY || status == TransferStatus.LOCAL_ONLY || status == TransferStatus.BLOCKED) {
            "the LOCAL_ONLY destination cannot be uploading"
        }
        require((status == TransferStatus.BLOCKED) == (blockReason != null)) { "a block reason belongs to BLOCKED only" }
        require(attempts >= 0) { "attempts must not be negative" }
        require(lastAttemptUtcMillis == null || lastAttemptUtcMillis >= 0) { "attempt time must not be negative" }
        require(attempts == 0 || lastAttemptUtcMillis != null) { "attempts need a last attempt time" }
        val moving = status != TransferStatus.LOCAL_ONLY && status != TransferStatus.BLOCKED
        require(!moving || eligibility == UploadEligibility.ELIGIBLE) { "only eligible recordings can be transferred" }
    }

    /**
     * Applies a policy decision made now. An allow marks the recording eligible; a denial makes
     * it ineligible and BLOCKED. Eligibility is a snapshot: evaluate again before each transfer.
     */
    fun withDecision(decision: PolicyDecision): RecordingTransfer = when (decision) {
        is PolicyDecision.Allow -> copy(eligibility = UploadEligibility.ELIGIBLE, blockReason = null, status = if (status == TransferStatus.BLOCKED) unblockedStatus() else status)
        is PolicyDecision.Deny -> copy(eligibility = UploadEligibility.NOT_ELIGIBLE, status = TransferStatus.BLOCKED, blockReason = decision.reason.blockReason)
    }

    private fun unblockedStatus() = if (destination == TransferDestination.LOCAL_ONLY) TransferStatus.LOCAL_ONLY else TransferStatus.PENDING_UPLOAD

    companion object {
        val LOCAL = RecordingTransfer()
    }
}

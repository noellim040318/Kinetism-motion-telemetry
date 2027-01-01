package com.kinetism.sensor.recording

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ResearchTransferPolicyTest {
    private val now = 2_000_000_000_000L
    private val allPermissions = ResearchPermission.entries.toSet()

    private fun auth(
        status: AuthorizationStatus = AuthorizationStatus.GRANTED,
        permissions: Set<ResearchPermission> = allPermissions,
        validFrom: Long? = null,
        expires: Long? = null,
        participant: ParticipantRef = PARTICIPANT,
    ) = CurrentResearchAuthorization(participant, ref("consent-now"), status, permissions, validFrom, expires)

    private fun evaluate(
        op: ResearchOperation,
        metadata: RecordingMetadata = researchMetadata(),
        authorization: CurrentResearchAuthorization? = auth(),
        engineering: EngineeringExportPolicy? = null,
    ) = ResearchTransferPolicy.evaluate(ResearchOperationRequest(metadata, op, now, authorization, engineering))

    private fun clinical() = researchMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE)

    private fun engineeringTest() = syntheticMetadata().copy(origin = DataOrigin.ENGINEERING_TEST)

    @Test
    fun routineClinicalDataIsNeverResearchEligible() {
        for (op in ResearchOperation.entries) {
            assertEquals(PolicyDecision.Deny(DenyReason.CLINICAL_CARE_NOT_RESEARCH_ELIGIBLE), evaluate(op, clinical()), op.name)
        }
        // Even a full current authorization does not change that.
        assertFalse(evaluate(ResearchOperation.AI_TRAINING, clinical(), auth()).isAllowed)
        assertFalse(evaluate(ResearchOperation.REMOTE_UPLOAD, clinical(), auth()).isAllowed)
    }

    @Test
    fun missingAuthorizationBlocksEveryResearchOperation() {
        for (op in ResearchOperation.entries) {
            assertEquals(PolicyDecision.Deny(DenyReason.NO_CURRENT_AUTHORIZATION), evaluate(op, authorization = null), op.name)
        }
    }

    @Test
    fun withdrawnAndNotGrantedAuthorizationIsRejected() {
        assertEquals(PolicyDecision.Deny(DenyReason.AUTHORIZATION_WITHDRAWN), evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(AuthorizationStatus.WITHDRAWN)))
        assertEquals(PolicyDecision.Deny(DenyReason.AUTHORIZATION_NOT_GRANTED), evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(AuthorizationStatus.NOT_GRANTED)))
    }

    @Test
    fun historicalConsentDoesNotAuthorizeAFutureTransfer() {
        val historical = researchMetadata()
        assertTrue(historical.research.isGranted)
        assertEquals(
            PolicyDecision.Deny(DenyReason.AUTHORIZATION_WITHDRAWN),
            evaluate(ResearchOperation.REMOTE_UPLOAD, historical, auth(AuthorizationStatus.WITHDRAWN)),
        )
        assertEquals(PolicyDecision.Deny(DenyReason.NO_CURRENT_AUTHORIZATION), evaluate(ResearchOperation.REMOTE_UPLOAD, historical, null))
    }

    @Test
    fun expiredOrNotYetValidAuthorizationIsRejected() {
        assertEquals(PolicyDecision.Deny(DenyReason.AUTHORIZATION_EXPIRED), evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(expires = now)))
        assertEquals(PolicyDecision.Deny(DenyReason.AUTHORIZATION_NOT_YET_VALID), evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(validFrom = now + 1)))
        assertTrue(evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(validFrom = now, expires = now + 1)).isAllowed)
    }

    @Test
    fun eachPermissionIsSeparate() {
        val exportOnly = auth(permissions = setOf(ResearchPermission.EXPORT_TRANSFER))
        assertTrue(evaluate(ResearchOperation.MANUAL_EXPORT, authorization = exportOnly).isAllowed)
        assertTrue(evaluate(ResearchOperation.LOCAL_WIFI_TRANSFER, authorization = exportOnly).isAllowed)
        assertTrue(evaluate(ResearchOperation.REMOTE_UPLOAD, authorization = exportOnly).isAllowed)
        assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), evaluate(ResearchOperation.AI_TRAINING, authorization = exportOnly))
        assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), evaluate(ResearchOperation.COMMERCIAL_AI_DEVELOPMENT, authorization = exportOnly))
        assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), evaluate(ResearchOperation.RECORD_RESEARCH, authorization = exportOnly))
        val training = auth(permissions = setOf(ResearchPermission.AI_TRAINING))
        assertTrue(evaluate(ResearchOperation.AI_TRAINING, authorization = training).isAllowed)
        assertFalse(evaluate(ResearchOperation.COMMERCIAL_AI_DEVELOPMENT, authorization = training).isAllowed)
        assertFalse(evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(permissions = emptySet())).isAllowed)
    }

    @Test
    fun validAuthorizedResearchTransferIsAllowed() {
        val decision = evaluate(ResearchOperation.REMOTE_UPLOAD)
        assertEquals(PolicyDecision.Allow(ResearchOperation.REMOTE_UPLOAD, exportLabel = null), decision)
    }

    @Test
    fun authorizationOfAnotherParticipantIsRejected() {
        val other = ParticipantRef.generate()
        assertEquals(PolicyDecision.Deny(DenyReason.PARTICIPANT_MISMATCH), evaluate(ResearchOperation.MANUAL_EXPORT, authorization = auth(participant = other)))
    }

    @Test
    fun syntheticExportStaysClearlySynthetic() {
        val decision = evaluate(ResearchOperation.MANUAL_EXPORT, syntheticMetadata(), authorization = null)
        assertEquals(PolicyDecision.Allow(ResearchOperation.MANUAL_EXPORT, ExportLabel.SYNTHETIC_DATA), decision)
        val notEngineering = syntheticMetadata().copy(purpose = RecordingPurpose.MMT_STRENGTH_RESEARCH)
        assertEquals(PolicyDecision.Deny(DenyReason.NOT_ENGINEERING_PURPOSE), evaluate(ResearchOperation.MANUAL_EXPORT, notEngineering, null))
    }

    @Test
    fun syntheticDataIsExcludedFromTrainingAndTransfer() {
        for (op in ResearchOperation.entries - ResearchOperation.MANUAL_EXPORT) {
            assertEquals(PolicyDecision.Deny(DenyReason.ARTIFICIAL_DATA_ENGINEERING_EXPORT_ONLY), evaluate(op, syntheticMetadata(), auth()), op.name)
        }
    }

    @Test
    fun engineeringTestDataNeedsAnExplicitPolicy() {
        assertEquals(PolicyDecision.Deny(DenyReason.ENGINEERING_POLICY_REQUIRED), evaluate(ResearchOperation.MANUAL_EXPORT, engineeringTest(), null))
        val policy = EngineeringExportPolicy(ref("eng-policy-1"))
        assertEquals(
            PolicyDecision.Allow(ResearchOperation.MANUAL_EXPORT, ExportLabel.ENGINEERING_TEST_DATA),
            evaluate(ResearchOperation.MANUAL_EXPORT, engineeringTest(), null, policy),
        )
        assertFalse(evaluate(ResearchOperation.AI_TRAINING, engineeringTest(), auth(), policy).isAllowed)
    }

    @Test
    fun completionAndDefaultsNeverImplyPermission() {
        val done = RecordingLifecycle().moveTo(RecordingState.STARTING).moveTo(RecordingState.RECORDING).moveTo(RecordingState.STOPPING).moveTo(RecordingState.COMPLETED)
        val record = RecordingRecord(researchMetadata(), RecordingOwnership("acct-1"), lifecycle = done)
        assertEquals(TransferDestination.LOCAL_ONLY, record.transfer.destination)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, record.transfer.eligibility)
        // The metadata still says "granted" from capture time; with nothing current, it is blocked.
        assertFalse(evaluate(ResearchOperation.MANUAL_EXPORT, record.metadata, null).isAllowed)
    }

    @Test
    fun decisionsDriveTransferEligibility() {
        val pending = RecordingTransfer(TransferDestination.REMOTE_SERVER, TransferStatus.PENDING_UPLOAD, UploadEligibility.ELIGIBLE)
        val denied = pending.withDecision(PolicyDecision.Deny(DenyReason.AUTHORIZATION_WITHDRAWN))
        assertEquals(TransferStatus.BLOCKED, denied.status)
        assertEquals(BlockReason.WITHDRAWN, denied.blockReason)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, denied.eligibility)
        val allowed = denied.withDecision(PolicyDecision.Allow(ResearchOperation.REMOTE_UPLOAD))
        assertEquals(TransferStatus.PENDING_UPLOAD, allowed.status)
        assertEquals(UploadEligibility.ELIGIBLE, allowed.eligibility)
        val local = RecordingTransfer.LOCAL.withDecision(PolicyDecision.Allow(ResearchOperation.MANUAL_EXPORT))
        assertEquals(TransferStatus.LOCAL_ONLY, local.status)
    }
}

class CommercialAiPolicyTest {
    private val now = 2_000_000_000_000L

    private fun evaluate(
        vararg permissions: ResearchPermission,
        op: ResearchOperation = ResearchOperation.COMMERCIAL_AI_DEVELOPMENT,
        metadata: RecordingMetadata = researchMetadata(),
    ) = ResearchTransferPolicy.evaluate(
        ResearchOperationRequest(metadata, op, now, CurrentResearchAuthorization(PARTICIPANT, ref("consent-now"), AuthorizationStatus.GRANTED, permissions.toSet())),
    )

    @Test
    fun commercialPermissionAloneIsNotEnoughForCommercialTraining() {
        assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), evaluate(ResearchPermission.COMMERCIAL_AI))
    }

    @Test
    fun aiTrainingPermissionAloneIsNotEnoughForCommercialTraining() {
        assertEquals(PolicyDecision.Deny(DenyReason.INSUFFICIENT_SCOPE), evaluate(ResearchPermission.AI_TRAINING))
    }

    @Test
    fun bothPermissionsAllowCommercialTrainingOnAuthorizedResearchData() {
        assertEquals(PolicyDecision.Allow(ResearchOperation.COMMERCIAL_AI_DEVELOPMENT), evaluate(ResearchPermission.AI_TRAINING, ResearchPermission.COMMERCIAL_AI))
    }

    @Test
    fun nonCommercialTrainingStillNeedsOnlyTheTrainingPermission() {
        assertTrue(evaluate(ResearchPermission.AI_TRAINING, op = ResearchOperation.AI_TRAINING).isAllowed)
        assertFalse(evaluate(ResearchPermission.COMMERCIAL_AI, op = ResearchOperation.AI_TRAINING).isAllowed)
    }

    @Test
    fun recordingAndExportPermissionsStayIndependentOfTheAiPermissions() {
        assertTrue(evaluate(ResearchPermission.RECORDING, op = ResearchOperation.RECORD_RESEARCH).isAllowed)
        assertTrue(evaluate(ResearchPermission.EXPORT_TRANSFER, op = ResearchOperation.REMOTE_UPLOAD).isAllowed)
        assertFalse(evaluate(ResearchPermission.AI_TRAINING, ResearchPermission.COMMERCIAL_AI, op = ResearchOperation.MANUAL_EXPORT).isAllowed)
        assertFalse(evaluate(ResearchPermission.EXPORT_TRANSFER, op = ResearchOperation.RECORD_RESEARCH).isAllowed)
    }

    @Test
    fun commercialTrainingKeepsEveryOtherCheck() {
        val both = arrayOf(ResearchPermission.AI_TRAINING, ResearchPermission.COMMERCIAL_AI)
        assertEquals(PolicyDecision.Deny(DenyReason.CLINICAL_CARE_NOT_RESEARCH_ELIGIBLE), evaluate(*both, metadata = researchMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE)))
        assertEquals(PolicyDecision.Deny(DenyReason.ARTIFICIAL_DATA_ENGINEERING_EXPORT_ONLY), evaluate(*both, metadata = syntheticMetadata()))
        val withdrawn = CurrentResearchAuthorization(PARTICIPANT, ref("c"), AuthorizationStatus.WITHDRAWN, both.toSet())
        val request = ResearchOperationRequest(researchMetadata(), ResearchOperation.COMMERCIAL_AI_DEVELOPMENT, now, withdrawn)
        assertEquals(PolicyDecision.Deny(DenyReason.AUTHORIZATION_WITHDRAWN), ResearchTransferPolicy.evaluate(request))
    }
}

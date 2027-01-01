package com.kinetism.sensor.recording

import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingMetadataTest {
    @Test
    fun validMetadataKeepsEveryField() {
        val m =
            researchMetadata().copy(
                exerciseId = ref("ex-12"),
                movement = Movement.ELBOW_FLEXION,
                side = Side.LEFT,
                movementType = MovementType.ACTIVE_ASSISTED,
                assistance = Assistance.GUIDE,
                gravity = GravityCondition.ANTI_GRAVITY,
                calibrationRef = ref("cal-1"),
                calibration = CalibrationSnapshot(ref("cal-1"), Quat(1.0, 0.0, 0.0, 0.0), null, 10),
                assessmentId = ref("assess-9"),
                firmwareVersion = ref("1.2.3"),
            )
        assertEquals(RecordingMetadata.CURRENT_SCHEMA_VERSION, m.schemaVersion)
        assertEquals(RecordingMetadata.PROTOCOL_PHYSIO_A_CSV8, m.protocolVersion)
        assertEquals(Side.LEFT, m.side)
        assertNull(m.calibration?.forearmOffset)
    }

    @Test
    fun missingOptionalMetadataStaysNull() {
        val m = researchMetadata()
        assertNull(m.parentSessionId)
        assertNull(m.exerciseId)
        assertNull(m.movement)
        assertNull(m.side)
        assertNull(m.assistance)
        assertNull(m.gravity)
        assertNull(m.calibration)
        assertNull(m.firmwareVersion)
        assertNull(m.assessmentId)
    }

    @Test
    fun referencesRejectNamesAndEmailAddresses() {
        assertFailsWith<IllegalArgumentException> { OpaqueRef("jane@example.com") }
        assertFailsWith<IllegalArgumentException> { OpaqueRef("Jane Doe") }
        assertFailsWith<IllegalArgumentException> { OpaqueRef("") }
        assertFailsWith<IllegalArgumentException> { OpaqueRef("a".repeat(65)) }
    }

    @Test
    fun participantReferenceIsARandomUuidOnly() {
        assertEquals(4, ParticipantRef.generate().value.version())
        assertTrue(ParticipantRef.generate() != ParticipantRef.generate())
        assertEquals(PARTICIPANT, ParticipantRef.parse(PARTICIPANT.toString().uppercase()))
        for (bad in listOf("P-0042", "Jane Doe", "jane@example.com", "+15551234567", "1-1-1-1-1", "", " " + PARTICIPANT, "$PARTICIPANT ")) {
            assertFailsWith<IllegalArgumentException>(bad) { ParticipantRef.parse(bad) }
        }
        // Name-based (version 3/5) and all-zero UUIDs are not random.
        assertFailsWith<IllegalArgumentException> { ParticipantRef.parse("00000000-0000-0000-0000-000000000000") }
        assertFailsWith<IllegalArgumentException> { ParticipantRef.parse("886313e1-3b8a-5372-9b90-0c9aee199e5d") }
    }

    @Test
    fun exportMetadataHasNoAccountOrIdentityFields() {
        val names = RecordingMetadata::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(names.none { "owner" in it || "account" in it || "email" in it || "name" in it || "token" in it || "password" in it }, names.toString())
        val record = RecordingRecord(researchMetadata(), RecordingOwnership("acct-secret-1"))
        assertEquals(researchMetadata(), record.exportMetadata())
        assertFalse("acct-secret-1" in record.ownership.toString())
    }

    @Test
    fun syntheticDataStaysSeparateFromClinicalData() {
        syntheticMetadata()
        assertFailsWith<IllegalArgumentException> { syntheticMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE) }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(sensorSource = Source.SIMULATOR) }
        assertFailsWith<IllegalArgumentException> { syntheticMetadata().copy(participantRef = PARTICIPANT) }
        assertFailsWith<IllegalArgumentException> { syntheticMetadata().copy(sensorSource = Source.BLUETOOTH) }
        assertFailsWith<IllegalArgumentException> { syntheticMetadata().copy(assessmentId = ref("a-1")) }
        assertFailsWith<IllegalArgumentException> {
            syntheticMetadata().copy(research = ResearchAuthorization(AuthorizationStatus.GRANTED, ref("c")))
        }
    }

    @Test
    fun researchAuthorizationDefaultsToNotGrantedAndIsSeparateFromLogin() {
        assertEquals(AuthorizationStatus.NOT_GRANTED, ResearchAuthorization().status)
        assertFalse(ResearchAuthorization().isGranted)
        assertFailsWith<IllegalArgumentException> { ResearchAuthorization(AuthorizationStatus.GRANTED) }
        // Routine clinical care is valid without research authorization.
        val care = researchMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE, research = ResearchAuthorization())
        assertFalse(care.research.isGranted)
        // Research data needs it.
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(research = ResearchAuthorization()) }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(participantRef = null) }
    }

    @Test
    fun metadataCarriesNoGrade() {
        val names = RecordingMetadata::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(names.none { "grade" in it || "mmt" in it }, names.toString())
    }

    @Test
    fun mmtLabelsKeepProvenanceAndRange() {
        val label = MmtLabel(REC_ID, ref("assess-9"), 4, LabelProvenance.CLINICIAN_CONFIRMED)
        assertTrue(label.isGroundTruth)
        assertFalse(label.copy(provenance = LabelProvenance.AI_PREDICTION).isGroundTruth)
        assertFalse(label.copy(provenance = LabelProvenance.AUTOMATIC_ESTIMATE).isGroundTruth)
        assertFailsWith<IllegalArgumentException> { label.copy(grade = 6) }
        assertFailsWith<IllegalArgumentException> { label.copy(grade = -1) }
    }

    @Test
    fun invalidVersionsAndTimestampsAreRejected() {
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(schemaVersion = 0) }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(protocolVersion = " ") }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(utcStartMillis = -1) }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(monotonicStartNanos = -1) }
        assertFailsWith<IllegalArgumentException> { researchMetadata().copy(sensorSource = Source.NONE) }
        assertFailsWith<IllegalArgumentException> {
            researchMetadata().copy(calibrationRef = ref("a"), calibration = CalibrationSnapshot(ref("b"), null, null, 0))
        }
    }
}

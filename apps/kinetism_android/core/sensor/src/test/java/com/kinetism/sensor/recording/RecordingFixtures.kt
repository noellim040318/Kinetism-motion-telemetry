package com.kinetism.sensor.recording

import com.kinetism.domain.sensor.Source
import java.util.UUID

internal val REC_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")

internal val PARTICIPANT = ParticipantRef.parse("3f2b8c1e-9a4d-4e6b-8c7a-1d2e3f4a5b6c")

internal fun ref(value: String) = OpaqueRef(value)

internal fun researchMetadata() = RecordingMetadata(
    recordingId = REC_ID,
    participantRef = PARTICIPANT,
    trigger = RecordingTrigger.MANUAL_RESEARCH,
    origin = DataOrigin.AUTHORIZED_RESEARCH,
    sensorSource = Source.BLUETOOTH,
    purpose = RecordingPurpose.MMT_STRENGTH_RESEARCH,
    research = ResearchAuthorization(AuthorizationStatus.GRANTED, ref("consent-7")),
    utcStartMillis = 1_700_000_000_000,
    monotonicStartNanos = 5_000,
    appVersion = ref("0.6.0.0"),
)

internal fun syntheticMetadata() = RecordingMetadata(
    recordingId = REC_ID,
    trigger = RecordingTrigger.MANUAL_RESEARCH,
    origin = DataOrigin.SYNTHETIC,
    sensorSource = Source.SIMULATOR,
    purpose = RecordingPurpose.ENGINEERING,
    utcStartMillis = 1,
    monotonicStartNanos = 1,
    appVersion = ref("0.6.0.0"),
)

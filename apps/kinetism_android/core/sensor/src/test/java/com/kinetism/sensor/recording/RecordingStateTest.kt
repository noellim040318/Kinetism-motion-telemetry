package com.kinetism.sensor.recording

import com.kinetism.domain.game.pnf3d.Assistance
import com.kinetism.domain.sensor.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class RecordingStateTest {
    @Test
    fun unknownQualityValuesStayUnknown() {
        val q = RecordingQuality()
        assertNull(q.durationNanos)
        assertNull(q.maxReceiveGapNanos)
        assertNull(q.sensorPacketLoss)
        assertNull(q.synchronizationErrorNanos)
        assertNull(q.decodedFrameHz)
        assertEquals(QualityStatus.NOT_ASSESSED, q.qualityStatus)
        assertNull(q.copy(durationNanos = 0).decodedFrameHz)
    }

    @Test
    fun observedFrequencyIsMeasuredNotAssumed() {
        val q = RecordingQuality(receivedNotifications = 50, validPackets = 50, decodedFrames = 50, upperReadings = 50, durationNanos = 2_000_000_000)
        assertEquals(25.0, q.decodedFrameHz!!, 1e-9)
    }

    @Test
    fun bothSensorsPresentDoesNotImplySynchronization() {
        val q = RecordingQuality(1, 1, 0, 1, 1, 1, 1)
        assertEquals(1, q.bothSensorFrames)
        assertNull(q.synchronizationErrorNanos)
        assertEquals(SyncStatus.UNKNOWN, SensorSynchronization.UNKNOWN.status)
    }

    @Test
    fun inconsistentCountersAreRejected() {
        assertFailsWith<IllegalArgumentException> { RecordingQuality(receivedNotifications = 3, validPackets = 1, invalidPackets = 1) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(decodedFrames = 1, upperReadings = 2) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(decodedFrames = 2, upperReadings = 1, forearmReadings = 1, bothSensorFrames = 2) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(decodedFrames = 1, upperReadings = 1, forearmReadings = 1, bothSensorFrames = 0) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(bufferDrops = -1) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(durationNanos = -1) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(maxReceiveGapNanos = -1) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(sensorPacketLoss = PerSensor(upper = -1L)) }
    }

    @Test
    fun rejectedQualityNeedsReasonsAndOnlyThen() {
        assertFailsWith<IllegalArgumentException> { RecordingQuality(qualityStatus = QualityStatus.REJECTED) }
        assertFailsWith<IllegalArgumentException> { RecordingQuality(qualityStatus = QualityStatus.ACCEPTABLE, failureReasons = setOf(QualityFailureReason.TOO_SHORT)) }
        RecordingQuality(qualityStatus = QualityStatus.REJECTED, failureReasons = setOf(QualityFailureReason.TOO_SHORT))
    }

    @Test
    fun unknownPacketLossIsDifferentFromZeroLoss() {
        assertNull(RecordingQuality().sensorPacketLoss)
        assertEquals(0L, RecordingQuality(sensorPacketLoss = PerSensor(0L, null)).sensorPacketLoss?.upper)
        assertNull(RecordingQuality(sensorPacketLoss = PerSensor(0L, null)).sensorPacketLoss?.forearm)
    }

    @Test
    fun lifecycleFollowsAllowedTransitions() {
        var l = RecordingLifecycle()
        l = l.moveTo(RecordingState.STARTING).moveTo(RecordingState.RECORDING).moveTo(RecordingState.STOPPING).moveTo(RecordingState.COMPLETED)
        assertEquals(RecordingState.COMPLETED, l.state)
        assertFailsWith<IllegalStateException> { l.moveTo(RecordingState.RECORDING) }
        assertFailsWith<IllegalStateException> { RecordingLifecycle().moveTo(RecordingState.RECORDING) }
    }

    @Test
    fun interruptionSurvivesRecovery() {
        val info = InterruptionInfo(EventReason.PROCESS_DIED, 99, 123)
        val recording = RecordingLifecycle().moveTo(RecordingState.STARTING).moveTo(RecordingState.RECORDING)
        val interrupted = recording.moveTo(RecordingState.INTERRUPTED, interruption = info)
        val recovered = interrupted.moveTo(RecordingState.RECOVERED, recoveredAtUtcMillis = 456)
        assertEquals(RecordingState.RECOVERED, recovered.state)
        assertEquals(info, recovered.interruption)
        assertEquals(456L, recovered.recoveredAtUtcMillis)
        assertFailsWith<IllegalArgumentException> { RecordingLifecycle(RecordingState.INTERRUPTED) }
        assertFailsWith<IllegalArgumentException> { RecordingLifecycle(RecordingState.FAILED) }
        assertFailsWith<IllegalStateException> { recording.moveTo(RecordingState.RECOVERED) }
    }

    @Test
    fun transferDefaultsToLocalOnly() {
        val t = RecordingTransfer()
        assertEquals(TransferDestination.LOCAL_ONLY, t.destination)
        assertEquals(TransferStatus.LOCAL_ONLY, t.status)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, t.eligibility)
        val record = RecordingRecord(researchMetadata(), RecordingOwnership("acct-1"))
        assertEquals(RecordingTransfer.LOCAL, record.transfer)
    }

    @Test
    fun recordingCompletionDoesNotChangeTransferState() {
        val done = RecordingLifecycle().moveTo(RecordingState.STARTING).moveTo(RecordingState.RECORDING).moveTo(RecordingState.STOPPING).moveTo(RecordingState.COMPLETED)
        val record = RecordingRecord(researchMetadata(), RecordingOwnership("acct-1"), lifecycle = done)
        assertEquals(RecordingState.COMPLETED, record.lifecycle.state)
        assertEquals(TransferStatus.LOCAL_ONLY, record.transfer.status)
        assertEquals(UploadEligibility.NOT_ELIGIBLE, record.transfer.eligibility)
    }

    @Test
    fun transferRulesAreEnforced() {
        assertFailsWith<IllegalArgumentException> { RecordingTransfer(status = TransferStatus.UPLOADED) }
        assertFailsWith<IllegalArgumentException> { RecordingTransfer(TransferDestination.REMOTE_SERVER, TransferStatus.UPLOADING) }
        assertFailsWith<IllegalArgumentException> { RecordingTransfer(TransferDestination.REMOTE_SERVER, TransferStatus.LOCAL_ONLY) }
        assertFailsWith<IllegalArgumentException> { RecordingTransfer(status = TransferStatus.BLOCKED) }
        assertFailsWith<IllegalArgumentException> { RecordingTransfer(attempts = 1) }
        RecordingTransfer(TransferDestination.REMOTE_SERVER, TransferStatus.PENDING_UPLOAD, UploadEligibility.ELIGIBLE)
        RecordingTransfer(status = TransferStatus.BLOCKED, blockReason = BlockReason.NOT_AUTHORIZED)
    }

    @Test
    fun onlyAuthorizedResearchCanLeaveThePhoneOverTheNetwork() {
        val pending = RecordingTransfer(TransferDestination.REMOTE_SERVER, TransferStatus.PENDING_UPLOAD, UploadEligibility.ELIGIBLE)
        RecordingRecord(researchMetadata(), RecordingOwnership("a"), transfer = pending)
        assertFailsWith<IllegalArgumentException> { RecordingRecord(syntheticMetadata(), RecordingOwnership("a"), transfer = pending) }
        val care = researchMetadata().copy(origin = DataOrigin.ROUTINE_CLINICAL_CARE)
        assertFailsWith<IllegalArgumentException> { RecordingRecord(care, RecordingOwnership("a"), transfer = pending) }
        RecordingRecord(syntheticMetadata(), RecordingOwnership("a"), transfer = RecordingTransfer(TransferDestination.MANUAL_EXPORT, TransferStatus.PENDING_UPLOAD, UploadEligibility.ELIGIBLE))
        assertFalse(syntheticMetadata().research.isGranted)
    }

    @Test
    fun eventsRequireTheirOwnDetailOnly() {
        RecordingEvent(REC_ID, 0, RecordingEventType.RECORDING_STARTED, 5)
        RecordingEvent(REC_ID, 1, RecordingEventType.REPETITION_STARTED, 6, repetitionIndex = 0)
        RecordingEvent(REC_ID, 2, RecordingEventType.SOURCE_CHANGED, 7, newSource = Source.WIFI)
        RecordingEvent(REC_ID, 3, RecordingEventType.ASSISTANCE_CHANGED, 8, newAssistance = Assistance.GUIDE)
        RecordingEvent(REC_ID, 4, RecordingEventType.CALIBRATION_CHANGED, 9, calibrationRef = ref("cal-2"))
        RecordingEvent(REC_ID, 5, RecordingEventType.RECORDING_INTERRUPTED, 10, reason = EventReason.SENSOR_LOST)
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, 0, RecordingEventType.REPETITION_COMPLETED, 5) }
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, 0, RecordingEventType.EXERCISE_PAUSED, 5, repetitionIndex = 1) }
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, 0, RecordingEventType.SOURCE_CHANGED, 5) }
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, 0, RecordingEventType.SOURCE_CHANGED, 5, newSource = Source.NONE) }
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, -1, RecordingEventType.RECORDING_STARTED, 5) }
        assertFailsWith<IllegalArgumentException> { RecordingEvent(REC_ID, 0, RecordingEventType.RECORDING_STARTED, -5) }
    }
}

package com.kinetism.sensor.recording

enum class CompletionStatus {
    COMPLETE,
    INTERRUPTED,
    FAILED,
}

enum class QualityStatus {
    NOT_ASSESSED,
    ACCEPTABLE,
    REJECTED,
}

enum class QualityFailureReason {
    TOO_SHORT,
    TOO_MANY_INVALID_PACKETS,
    LARGE_RECEIVE_GAP,
    BUFFER_DROPS,
    WRITE_ERRORS,
    UPPER_SENSOR_MISSING,
    FOREARM_SENSOR_MISSING,
    SENSOR_PACKET_LOSS,
    SYNCHRONIZATION_ERROR,
    INTERRUPTED,
    PROCESSING_ERRORS,
    UNPROCESSED_NOTIFICATIONS,
    ENGINE_FAILURE,
}

/**
 * Counters the app itself keeps are known, so zero is a real zero. Anything it cannot know
 * ([durationNanos], [maxReceiveGapNanos], [sensorPacketLoss], [synchronizationErrorNanos]) is
 * `null`, never zero. No sampling rate is assumed: [observedReceiveHz] is measured.
 */
data class RecordingQuality(
    val receivedNotifications: Long = 0,
    val validPackets: Long = 0,
    val invalidPackets: Long = 0,
    val decodedFrames: Long = 0,
    val upperReadings: Long = 0,
    val forearmReadings: Long = 0,
    /** Frames with both orientations. Says nothing about whether their acquisition times align. */
    val bothSensorFrames: Long = 0,
    val bufferDrops: Long = 0,
    val fileWriteErrors: Long = 0,
    val disconnections: Long = 0,
    /**
     * Notifications received but never classified as valid or invalid: local buffer drops,
     * processing errors and packets still unprocessed when the recording ended.
     */
    val undecodedNotifications: Long = 0,
    val durationNanos: Long? = null,
    val maxReceiveGapNanos: Long? = null,
    /** Packets the sensor numbered but the phone never received. `null` when unknown. */
    val sensorPacketLoss: PerSensor<Long>? = null,
    val synchronizationErrorNanos: Long? = null,
    val completion: CompletionStatus = CompletionStatus.COMPLETE,
    val qualityStatus: QualityStatus = QualityStatus.NOT_ASSESSED,
    val failureReasons: Set<QualityFailureReason> = emptySet(),
) {
    init {
        val counters = listOf(receivedNotifications, validPackets, invalidPackets, decodedFrames, upperReadings, forearmReadings, bothSensorFrames, bufferDrops, fileWriteErrors, disconnections, undecodedNotifications)
        require(counters.all { it >= 0 }) { "counters must not be negative" }
        require(validPackets + invalidPackets + undecodedNotifications == receivedNotifications) { "valid + invalid + undecoded notifications must equal received notifications" }
        require(upperReadings <= decodedFrames && forearmReadings <= decodedFrames) { "readings cannot exceed decoded frames" }
        require(bothSensorFrames <= upperReadings && bothSensorFrames <= forearmReadings) { "both-sensor frames cannot exceed either sensor's readings" }
        require(upperReadings + forearmReadings - bothSensorFrames <= decodedFrames) { "sensor readings do not fit the decoded frame count" }
        require(durationNanos == null || durationNanos >= 0) { "duration must not be negative" }
        require(maxReceiveGapNanos == null || maxReceiveGapNanos >= 0) { "receive gap must not be negative" }
        require(synchronizationErrorNanos == null || synchronizationErrorNanos >= 0) { "synchronization error must not be negative" }
        require(sensorPacketLoss == null || (sensorPacketLoss.upper ?: 0) >= 0 && (sensorPacketLoss.forearm ?: 0) >= 0) { "packet loss must not be negative" }
        require((qualityStatus == QualityStatus.REJECTED) == failureReasons.isNotEmpty()) { "rejected quality needs reasons; other statuses have none" }
    }

    /*
     * Rates. Denominator for every "per second" metric: [durationNanos], the whole observation
     * window of the recording (monotonic stop minus monotonic start), not first-to-last packet.
     * Each is `null` when the duration is unknown or zero, and `0.0` when the duration is
     * positive and the count is zero. They are phone-side counts of what arrived. None is the
     * IMU acquisition rate, which only sensor timestamps can give, and none says whether the two
     * sensors' acquisition times are synchronized.
     */

    /** [receivedNotifications] / duration: Bluetooth notifications of any validity. */
    val receivedNotificationHz: Double? get() = perSecond(receivedNotifications)

    /** [decodedFrames] / duration: frames the parser accepted. */
    val decodedFrameHz: Double? get() = perSecond(decodedFrames)

    /** [upperReadings] / duration: frames carrying an upper-arm orientation. */
    val upperArmReadingHz: Double? get() = perSecond(upperReadings)

    /** [forearmReadings] / duration: frames carrying a forearm orientation. */
    val forearmReadingHz: Double? get() = perSecond(forearmReadings)

    /** [bothSensorFrames] / duration: frames with both orientations in one packet. */
    val bothSensorsPresentHz: Double? get() = perSecond(bothSensorFrames)

    /**
     * [invalidPackets] / [receivedNotifications] x 100: malformed notifications only. Excludes
     * [bufferDrops] (local) and [sensorPacketLoss] (sensor to phone). `null` with no notifications.
     */
    val invalidNotificationPercent: Double?
        get() = if (receivedNotifications > 0) invalidPackets * 100.0 / receivedNotifications else null

    /*
     * Runtime percentages derived from the counters above; none is persisted. Each is `null` when
     * its denominator is zero. A successfully decoded notification is one counted in
     * [decodedFrames]: the current protocol carries exactly one frame per notification.
     * [validPackets] is not used, as it also counts packets the decoder found inconsistent.
     * Availability says what a frame carried, not that the sensors are synchronized, and nothing
     * here is hardware packet loss.
     */

    /** [upperReadings] / [decodedFrames] x 100. */
    val upperArmAvailabilityPercent: Double? get() = percent(upperReadings, decodedFrames)

    /** [forearmReadings] / [decodedFrames] x 100. */
    val forearmAvailabilityPercent: Double? get() = percent(forearmReadings, decodedFrames)

    /** [bothSensorFrames] / [decodedFrames] x 100. */
    val pairedCoveragePercent: Double? get() = percent(bothSensorFrames, decodedFrames)

    /** [bothSensorFrames] / [receivedNotifications] x 100, local buffer drops included in the latter. */
    val endToEndPairedYieldPercent: Double? get() = percent(bothSensorFrames, receivedNotifications)

    /** [decodedFrames] / [receivedNotifications] x 100. */
    val decodeSuccessPercent: Double? get() = percent(decodedFrames, receivedNotifications)

    private fun percent(
        part: Long,
        whole: Long,
    ): Double? = if (whole > 0) part * 100.0 / whole else null

    /** Same value as [decodedFrameHz]. Kept for older callers; the name was ambiguous. */
    @Deprecated("Ambiguous name", ReplaceWith("decodedFrameHz"))
    val observedReceiveHz: Double? get() = decodedFrameHz

    private fun perSecond(count: Long): Double? = durationNanos?.takeIf { it > 0 }?.let { count * 1e9 / it }
}

/**
 * The counters of a running recording as a [RecordingQuality], so its percentages and rates have
 * one definition. Null when the snapshot was taken between two counter updates.
 */
fun RecordingStats.liveQuality(): RecordingQuality? = try {
    RecordingQuality(
        receivedNotifications = received,
        validPackets = decoded + inconsistent,
        invalidPackets = malformed,
        decodedFrames = decoded,
        upperReadings = upperReadings,
        forearmReadings = forearmReadings,
        bothSensorFrames = bothSensorFrames,
        bufferDrops = bufferDrops,
        fileWriteErrors = outputErrors,
        disconnections = disconnections,
        undecodedNotifications = received - decoded - inconsistent - malformed,
        durationNanos = durationNanos,
        maxReceiveGapNanos = maxReceiveGapNanos,
    )
} catch (_: IllegalArgumentException) {
    null
}

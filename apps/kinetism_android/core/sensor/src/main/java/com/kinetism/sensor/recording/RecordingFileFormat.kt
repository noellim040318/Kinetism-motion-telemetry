package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import com.kinetism.domain.math.Vec3
import java.util.Base64

/*
 * The on-disk format of one recording, version 1. CSV and JSON are UTF-8 without BOM. CSV rows
 * end with "\n" and follow RFC 4180 quoting. An unavailable value is an empty CSV field or a
 * JSON null, never zero. Numbers are written with `toString`, which does not depend on the
 * locale and reads back to the same Double.
 *
 * Time: `*_time_ns` is the phone's monotonic clock at receipt, in nanoseconds since the
 * recording started. It is not the sensor's acquisition time. Sensor timestamps keep their own
 * value and time base.
 *
 * Quaternions: components are always in the order x, y, z, w. `wire` is as sent (not
 * normalized, unitless; all zero marks an absent sensor). `norm` is the unit quaternion.
 * Accelerometer values are m/s², gyroscope values rad/s.
 */

internal object RecordingFiles {
    const val FORMAT = "kinetism.recording"
    const val FORMAT_VERSION = 1
    const val DIRECTORY = "recordings"
    const val INCOMPLETE = ".incomplete"
    const val MANIFEST = "manifest.json"
    const val PACKETS = "ble_packets.csv"
    const val SAMPLES = "samples.csv"
    const val EVENTS = "events.csv"
    const val QUALITY = "quality.json"
    const val CHECKSUMS = "checksums.sha256"

    /** The files the checksum file lists, in its order. */
    val CHECKSUMMED = listOf(MANIFEST, PACKETS, SAMPLES, EVENTS, QUALITY)
}

private val SENSORS = listOf("upper", "forearm")

private fun perSensor(vararg names: String) = SENSORS.flatMap { sensor -> names.map { "${sensor}_$it" } }

internal val PACKET_HEADER: List<String> =
    listOf("recording_id", "packet_id", "receive_time_ns", "payload_base64", "parse_status", "parse_error", "parse_error_detail", "inconsistency") +
        perSensor("sensor_timestamp", "sensor_timestamp_base") +
        perSensor("sequence")

internal val SAMPLE_HEADER: List<String> =
    listOf("recording_id", "packet_id", "sample_index", "receive_time_ns") +
        perSensor("wire_x", "wire_y", "wire_z", "wire_w") +
        perSensor("norm_x", "norm_y", "norm_z", "norm_w") +
        perSensor("orientation_available") +
        perSensor("sensor_timestamp", "sensor_timestamp_base") +
        perSensor("sequence") +
        listOf("sync_status", "sync_offset_ns", "sync_error_bound_ns") +
        perSensor("accuracy") +
        perSensor("accel_x", "accel_y", "accel_z", "gyro_x", "gyro_y", "gyro_z")

internal val EVENT_HEADER: List<String> =
    listOf("recording_id", "event_index", "time_ns", "event_type", "reason", "repetition_index", "new_source", "new_assistance", "calibration_ref")

internal fun csvRow(fields: List<Any?>): String = fields.joinToString(",", postfix = "\n") { field ->
    val text = field?.toString() ?: ""
    if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + text.replace("\"", "\"\"") + "\"" else text
}

private fun <T : Any> both(value: PerSensor<T>) = listOf(value.upper, value.forearm)

private fun timestamps(value: PerSensor<AcquisitionTimestamp>) = both(value).flatMap { listOf(it?.value, it?.base) }

private fun xyz(value: Vec3?) = listOf(value?.x, value?.y, value?.z)

internal fun packetRow(
    packet: RawSensorPacket,
    startNanos: Long,
): String = csvRow(
    listOf(
        packet.recordingId,
        packet.packetId,
        packet.receivedAtNanos - startNanos,
        Base64.getEncoder().encodeToString(packet.payload),
        packet.parse.status,
        packet.parse.error?.kind,
        packet.parse.error?.detail,
        packet.inconsistency,
    ) + timestamps(packet.acquisition) + both(packet.sensorSequence),
)

internal fun sampleRow(
    sample: DecodedSensorSample,
    startNanos: Long,
): String = csvRow(
    listOf(sample.recordingId, sample.packetId, sample.sampleIndex, sample.receivedAtNanos - startNanos) +
        both(sample.wire).flatMap { listOf(it?.x, it?.y, it?.z, it?.w) } +
        both(sample.normalized).flatMap { listOf(it?.x, it?.y, it?.z, it?.w) } +
        listOf(sample.normalized.upper != null, sample.normalized.forearm != null) +
        timestamps(sample.acquisition) +
        both(sample.sensorSequence) +
        listOf(sample.synchronization.status, sample.synchronization.offsetNanos, sample.synchronization.errorBoundNanos) +
        both(sample.accuracy) +
        both(sample.inertial).flatMap { xyz(it?.accel) + xyz(it?.gyro) },
)

internal fun eventRow(
    event: RecordingEvent,
    startNanos: Long,
): String = csvRow(
    listOf(
        event.recordingId,
        event.index,
        event.atMonotonicNanos - startNanos,
        event.type,
        event.reason,
        event.repetitionIndex,
        event.newSource,
        event.newAssistance,
        event.calibrationRef,
    ),
)

private fun quat(q: Quat?) = q?.let { mapOf("x" to it.x, "y" to it.y, "z" to it.z, "w" to it.w) }

/**
 * `manifest.json`. Holds no ownership, account, consent or assessment reference. [summary] is
 * null while recording; [failed] overrides it when the files could not be finalized.
 */
internal fun manifestJson(
    record: RecordingRecord,
    summary: RecordingSummary?,
    failed: Boolean,
): String {
    val m = record.metadata
    val lifecycle = summary?.record?.lifecycle ?: record.lifecycle
    val duration = summary?.stats?.durationNanos
    val interruption = lifecycle.interruption
    val withdrawn = interruption?.reason?.takeIf { it == EventReason.AUTHORIZATION_WITHDRAWN || it == EventReason.AUTHORIZATION_EXPIRED }
    return json(
        linkedMapOf(
            "format" to RecordingFiles.FORMAT,
            "formatVersion" to RecordingFiles.FORMAT_VERSION,
            "metadataSchemaVersion" to m.schemaVersion,
            "recordingId" to m.recordingId.toString(),
            "parentSessionId" to m.parentSessionId?.toString(),
            "participantRef" to m.participantRef?.toString(),
            "dataOrigin" to m.origin.name,
            "synthetic" to (m.origin == DataOrigin.SYNTHETIC),
            "artificial" to m.origin.isArtificial,
            "trigger" to m.trigger.name,
            "sensorSource" to m.sensorSource.name,
            "purpose" to m.purpose.name,
            "exerciseId" to m.exerciseId?.value,
            "movement" to m.movement?.name,
            "side" to m.side?.name,
            "movementType" to m.movementType?.name,
            "gravity" to m.gravity?.name,
            "assistance" to m.assistance?.name,
            "calibrationRef" to m.calibrationRef?.value,
            "calibration" to m.calibration?.let {
                linkedMapOf(
                    "reference" to it.reference.value,
                    "capturedAtUtcMillis" to it.capturedAtUtcMillis,
                    "upperOffset" to quat(it.upperOffset),
                    "forearmOffset" to quat(it.forearmOffset),
                )
            },
            "protocolVersion" to m.protocolVersion,
            "appVersion" to m.appVersion.value,
            "firmwareVersion" to m.firmwareVersion?.value,
            "utcStartMillis" to m.utcStartMillis,
            // Start plus monotonic duration, so a wall-clock change cannot distort it.
            "utcEndMillis" to duration?.let { m.utcStartMillis + it / 1_000_000 },
            "durationNanos" to duration,
            "quaternionOrder" to "x,y,z,w",
            "clocks" to linkedMapOf(
                "receiveTime" to "phone monotonic clock at receipt, nanoseconds since recording start",
                "sensorTimestamp" to "sensor clock in the time base named beside it",
                "utc" to "phone wall clock, milliseconds since the Unix epoch",
            ),
            "lifecycle" to linkedMapOf(
                "state" to if (failed) RecordingState.FAILED.name else lifecycle.state.name,
                "interruptionReason" to interruption?.reason?.name,
                "interruptionTimeNanos" to interruption?.let { it.atMonotonicNanos - m.monotonicStartNanos },
                "failureReason" to if (failed) (lifecycle.failureReason ?: EventReason.OUTPUT_ERROR).name else lifecycle.failureReason?.name,
            ),
            // Export always needs the authorization in force at that time; this only records a block.
            "exportBlockedReason" to withdrawn?.name,
        ),
    )
}

/** Rows that reached the file and were closed without an error. */
internal data class PersistedCounts(
    val packets: Long,
    val samples: Long,
    val events: Long,
)

/** `quality.json`. `engine` counts what was processed, `persisted` what is in the files. */
internal fun qualityJson(
    summary: RecordingSummary,
    persisted: PersistedCounts,
    failed: Boolean,
): String {
    val s = summary.stats
    val q = summary.quality
    return json(
        linkedMapOf(
            "recordingId" to summary.recordingId.toString(),
            "engine" to linkedMapOf(
                "receivedNotifications" to s.received,
                "enqueuedNotifications" to s.enqueued,
                "validNotifications" to q.validPackets,
                "malformedNotifications" to s.malformed,
                "inconsistentNotifications" to s.inconsistent,
                "decodedFrames" to s.decoded,
                "upperArmReadings" to s.upperReadings,
                "forearmReadings" to s.forearmReadings,
                "bothSensorFrames" to s.bothSensorFrames,
                "localBufferDrops" to s.bufferDrops,
                "processingErrors" to s.processingErrors,
                "outputErrors" to s.outputErrors,
                "unprocessedNotifications" to s.unprocessed,
                "discardedNotifications" to s.discarded,
                "packetsWritten" to s.packetsWritten,
                "samplesWritten" to s.samplesWritten,
                "eventsWritten" to s.eventsWritten,
                "eventsDropped" to s.eventsDropped,
                "disconnections" to s.disconnections,
                "maxQueueDepth" to s.maxQueueDepth,
                "concurrentSubmissions" to s.concurrentSubmissions,
            ),
            "persisted" to linkedMapOf("packets" to persisted.packets, "samples" to persisted.samples, "events" to persisted.events),
            "durationNanos" to q.durationNanos,
            "receivedNotificationHz" to q.receivedNotificationHz,
            "decodedFrameHz" to q.decodedFrameHz,
            "maxReceiveGapNanos" to q.maxReceiveGapNanos,
            "invalidNotificationPercent" to q.invalidNotificationPercent,
            "hardwarePacketLoss" to q.sensorPacketLoss?.let { mapOf("upper" to it.upper, "forearm" to it.forearm) },
            "synchronizationErrorNanos" to q.synchronizationErrorNanos,
            "fullyAccounted" to s.fullyAccounted,
            "qualityStatus" to if (failed) QualityStatus.REJECTED.name else q.qualityStatus.name,
            "failureReasons" to (if (failed) q.failureReasons + QualityFailureReason.WRITE_ERRORS else q.failureReasons).map { it.name },
            "completionStatus" to if (failed) CompletionStatus.FAILED.name else q.completion.name,
        ),
    )
}

/** A small JSON writer for maps, lists, strings, numbers, booleans and null. */
internal fun json(value: Any?): String = StringBuilder().apply { appendJson(value, "") }.append('\n').toString()

private fun StringBuilder.appendJson(
    value: Any?,
    indent: String,
) {
    val inner = "$indent  "
    when (value) {
        null -> append("null")
        is Boolean, is Int, is Long -> append(value)
        is Double -> append(if (value.isFinite()) value.toString() else "null")
        is Map<*, *> -> appendBlock('{', '}', value.entries, indent) {
            appendString(it.key.toString())
            append(": ")
            appendJson(it.value, inner)
        }
        is Collection<*> -> appendBlock('[', ']', value, indent) { appendJson(it, inner) }
        else -> appendString(value.toString())
    }
}

private fun <T> StringBuilder.appendBlock(
    open: Char,
    close: Char,
    items: Collection<T>,
    indent: String,
    item: StringBuilder.(T) -> Unit,
) {
    append(open)
    items.forEachIndexed { i, it ->
        append(if (i == 0) "\n" else ",\n").append(indent).append("  ")
        item(it)
    }
    if (items.isNotEmpty()) append('\n').append(indent)
    append(close)
}

private fun StringBuilder.appendString(text: String) {
    append('"')
    for (c in text) {
        when {
            c == '"' || c == '\\' -> append('\\').append(c)
            c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
    }
    append('"')
}

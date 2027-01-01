package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.SensorFrame
import java.util.UUID
import kotlin.math.abs

/** Ways the raw-value extraction can disagree with [FrameParser]. */
enum class DecoderInconsistency {
    /** The parser accepted the packet but the eight raw numbers could not be read. */
    RAW_VALUES_UNREADABLE,

    /** A sensor is present for the parser and absent for the raw values, or the reverse. */
    ORIENTATION_PRESENCE_MISMATCH,

    /** Both agree a sensor is present but the normalized values differ. */
    NORMALIZED_VALUE_MISMATCH,
}

sealed class DecodeResult {
    abstract val packet: RawSensorPacket

    /** A valid packet and the sample decoded from it (packet id, recording id and sample 0). */
    data class Decoded(
        override val packet: RawSensorPacket,
        val sample: DecodedSensorSample,
    ) : DecodeResult()

    /** [FrameParser] rejected the packet. It is kept as received; there is no sample. */
    data class Malformed(
        override val packet: RawSensorPacket,
    ) : DecodeResult()

    /** The parser and the raw extraction disagree. No sample is made; research code must not use it. */
    data class Inconsistent(
        override val packet: RawSensorPacket,
        val problem: DecoderInconsistency,
    ) : DecodeResult()
}

/**
 * Turns one raw Bluetooth notification into a [RawSensorPacket] and, when valid, a
 * [DecodedSensorSample] holding both the original wire values and the normalized quaternions.
 *
 * [FrameParser] (the [parser]) decides validity and supplies the normalized orientations. The
 * decoder only adds the original numbers, read once and only for packets the parser accepted.
 * It keeps no state, so it is safe to call from any thread: the Bluetooth callback needs to
 * hand over only the bytes and the monotonic receive time, and may decode later.
 *
 * Acquisition times, sequence numbers, synchronization, accuracy and inertial data stay unset:
 * the current protocol carries none.
 */
class RecordingPacketDecoder(
    private val recordingId: UUID,
    private val parser: (ByteArray) -> FrameResult = FrameParser::parse,
) {
    fun decode(
        packetId: Long,
        receivedAtNanos: Long,
        payload: ByteArray,
    ): DecodeResult {
        val result = parser(payload)
        val outcome =
            when (result) {
                is FrameResult.Ok -> ParseOutcome(ParseStatus.VALID)
                is FrameResult.Err -> ParseOutcome(ParseStatus.INVALID, PacketParseError.from(result.error))
            }
        val packet = RawSensorPacket(recordingId, packetId, receivedAtNanos, payload, outcome)
        if (result !is FrameResult.Ok) return DecodeResult.Malformed(packet)

        fun inconsistent(problem: DecoderInconsistency) = DecodeResult.Inconsistent(
            RawSensorPacket(recordingId, packetId, receivedAtNanos, payload, outcome, inconsistency = problem),
            problem,
        )
        val values = extractWireValues(payload) ?: return inconsistent(DecoderInconsistency.RAW_VALUES_UNREADABLE)
        val upper = WireQuaternion(values[0], values[1], values[2], values[3])
        val forearm = WireQuaternion(values[4], values[5], values[6], values[7])
        val problem = check(result.frame, upper, forearm)
        if (problem != null) return inconsistent(problem)

        val sample =
            DecodedSensorSample(
                recordingId = recordingId,
                packetId = packetId,
                sampleIndex = 0,
                receivedAtNanos = receivedAtNanos,
                wire = PerSensor(upper, forearm),
                normalized = PerSensor(result.frame.upper, result.frame.forearm),
            )
        return DecodeResult.Decoded(packet, sample)
    }

    private fun check(
        frame: SensorFrame,
        upper: WireQuaternion,
        forearm: WireQuaternion,
    ): DecoderInconsistency? {
        val pairs = listOf(frame.upper to upper.normalized(), frame.forearm to forearm.normalized())
        for ((fromParser, fromRaw) in pairs) {
            if ((fromParser == null) != (fromRaw == null)) return DecoderInconsistency.ORIENTATION_PRESENCE_MISMATCH
            if (fromParser != null && fromRaw != null && !near(fromParser, fromRaw)) return DecoderInconsistency.NORMALIZED_VALUE_MISMATCH
        }
        return null
    }

    private fun near(
        a: Quat,
        b: Quat,
    ) = abs(a.w - b.w) < EPS && abs(a.x - b.x) < EPS && abs(a.y - b.y) < EPS && abs(a.z - b.z) < EPS

    private companion object {
        const val EPS = 1e-12
    }
}

/**
 * Reads the eight comma-separated numbers (x, y, z, w of upper arm, then of forearm) from a
 * payload the parser already accepted. Uses the parser's own trimming (whitespace and NUL).
 * Returns `null` if the text is not exactly eight finite numbers.
 */
internal fun extractWireValues(payload: ByteArray): DoubleArray? {
    val text = String(payload, Charsets.UTF_8).trim { it.isWhitespace() || it == '\u0000' }
    val values = DoubleArray(8)
    var start = 0
    for (i in 0 until 8) {
        val comma = text.indexOf(',', start)
        if (i == 7 == (comma >= 0)) return null
        val end = if (i == 7) text.length else comma
        val value = text.substring(start, end).trim().toDoubleOrNull() ?: return null
        if (!value.isFinite()) return null
        values[i] = value
        start = end + 1
    }
    return values
}

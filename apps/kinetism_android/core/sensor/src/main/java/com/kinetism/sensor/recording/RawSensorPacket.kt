package com.kinetism.sensor.recording

import com.kinetism.domain.sensor.FrameError
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import java.util.UUID

enum class ParseStatus {
    VALID,
    INVALID,
}

enum class PacketErrorKind {
    NOT_UTF8,
    WRONG_FIELD_COUNT,
    NOT_A_NUMBER,
    NO_ORIENTATION,
}

/** Why a packet failed to parse. [detail] is the field count or the 0-based bad field index. */
data class PacketParseError(
    val kind: PacketErrorKind,
    val detail: Int? = null,
) {
    companion object {
        fun from(error: FrameError): PacketParseError = when (error) {
            FrameError.NotUtf8 -> PacketParseError(PacketErrorKind.NOT_UTF8)
            is FrameError.WrongFieldCount -> PacketParseError(PacketErrorKind.WRONG_FIELD_COUNT, error.count)
            is FrameError.NotANumber -> PacketParseError(PacketErrorKind.NOT_A_NUMBER, error.index)
            FrameError.NoOrientation -> PacketParseError(PacketErrorKind.NO_ORIENTATION)
        }
    }
}

/** Parse status and error that agree: a valid packet has no error, an invalid one has one. */
data class ParseOutcome(
    val status: ParseStatus,
    val error: PacketParseError? = null,
) {
    init {
        require((status == ParseStatus.VALID) == (error == null)) { "an invalid packet needs an error and a valid one has none" }
    }

    companion object {
        /** Runs the existing [FrameParser] without changing it. */
        fun of(payload: ByteArray): ParseOutcome = when (val result = FrameParser.parse(payload)) {
            is FrameResult.Ok -> ParseOutcome(ParseStatus.VALID)
            is FrameResult.Err -> ParseOutcome(ParseStatus.INVALID, PacketParseError.from(result.error))
        }
    }
}

/**
 * One Bluetooth notification exactly as received. The payload is copied in and out, so no
 * caller can change it, and a malformed payload is kept unchanged.
 */
class RawSensorPacket(
    val recordingId: UUID,
    /** Sequential per recording, assigned locally from 0. */
    val packetId: Long,
    /** Phone monotonic clock at receipt, nanoseconds. */
    val receivedAtNanos: Long,
    payload: ByteArray,
    val parse: ParseOutcome,
    val sensorSequence: PerSensor<Long> = PerSensor(),
    val acquisition: PerSensor<AcquisitionTimestamp> = PerSensor(),
    /** Set when the parser accepted the packet but the decoder could not use it. */
    val inconsistency: DecoderInconsistency? = null,
) {
    private val bytes: ByteArray = payload.copyOf()

    init {
        require(packetId >= 0) { "packet id must not be negative" }
        require(receivedAtNanos >= 0) { "receive time must not be negative" }
        require((sensorSequence.upper ?: 0) >= 0 && (sensorSequence.forearm ?: 0) >= 0) { "sensor sequence must not be negative" }
    }

    /** A fresh copy on every call. */
    val payload: ByteArray get() = bytes.copyOf()

    val payloadSize: Int get() = bytes.size

    override fun equals(other: Any?): Boolean = other is RawSensorPacket &&
        recordingId == other.recordingId &&
        packetId == other.packetId &&
        receivedAtNanos == other.receivedAtNanos &&
        bytes.contentEquals(other.bytes) &&
        parse == other.parse &&
        sensorSequence == other.sensorSequence &&
        acquisition == other.acquisition &&
        inconsistency == other.inconsistency

    override fun hashCode(): Int = listOf(recordingId, packetId, receivedAtNanos, bytes.contentHashCode(), parse, sensorSequence, acquisition, inconsistency).hashCode()

    override fun toString(): String = "RawSensorPacket(recordingId=$recordingId, packetId=$packetId, bytes=${bytes.size}, parse=$parse)"

    companion object {
        /** Builds a packet and classifies the payload with the existing parser. */
        fun received(
            recordingId: UUID,
            packetId: Long,
            receivedAtNanos: Long,
            payload: ByteArray,
        ): RawSensorPacket = RawSensorPacket(recordingId, packetId, receivedAtNanos, payload, ParseOutcome.of(payload))
    }
}

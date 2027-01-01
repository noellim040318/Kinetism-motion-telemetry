package com.kinetism.domain.sensor

import com.kinetism.domain.math.Quat
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * One `Physio_A` reading (desktop `sensor/frame.rs`): upper-arm (master) then forearm
 * (slave) orientation. A sensor that has not reported is `null`, not an error, so
 * shoulder measurements keep working with the upper-arm sensor alone.
 */
data class SensorFrame(
    val upper: Quat?,
    val forearm: Quat?,
) {
    val isPaired: Boolean get() = upper != null && forearm != null
}

/** A frame and its arrival time on a monotonic clock (nanoseconds). */
data class TimedFrame(
    val frame: SensorFrame,
    val atNanos: Long,
)

sealed class FrameError(
    val message: String,
) {
    data object NotUtf8 : FrameError("packet is not UTF-8 text")

    data class WrongFieldCount(
        val count: Int,
    ) : FrameError("expected 8 values, got $count")

    /** `index` is 0-based; the message counts from 1 for people reading it. */
    data class NotANumber(
        val index: Int,
    ) : FrameError("value ${index + 1} is not a finite number")

    data object NoOrientation : FrameError("neither sensor reported an orientation")

    override fun toString(): String = message
}

sealed class FrameResult {
    data class Ok(
        val frame: SensorFrame,
    ) : FrameResult()

    data class Err(
        val error: FrameError,
    ) : FrameResult()
}

object FrameParser {
    private val rustFloat = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?$")

    private fun quatFromXyzw(
        v: DoubleArray,
        offset: Int,
    ): Quat? = Quat(v[offset + 3], v[offset], v[offset + 1], v[offset + 2]).normalized()

    /** Parses the eight comma-separated `x,y,z,w` values: upper arm then forearm. */
    fun parse(bytes: ByteArray): FrameResult {
        val decoder =
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text =
            try {
                decoder.decode(ByteBuffer.wrap(bytes)).toString()
            } catch (_: CharacterCodingException) {
                return FrameResult.Err(FrameError.NotUtf8)
            }
        val trimmed = text.trim { it.isWhitespace() || it == '\u0000' }
        val parts = trimmed.split(',')
        if (parts.size != 8) return FrameResult.Err(FrameError.WrongFieldCount(parts.size))
        val values = DoubleArray(8)
        for ((i, part) in parts.withIndex()) {
            val value = parseRustF64(part.trim()) ?: return FrameResult.Err(FrameError.NotANumber(i))
            if (!value.isFinite()) return FrameResult.Err(FrameError.NotANumber(i))
            values[i] = value
        }
        val upper = quatFromXyzw(values, 0)
        val forearm = quatFromXyzw(values, 4)
        if (upper == null && forearm == null) return FrameResult.Err(FrameError.NoOrientation)
        return FrameResult.Ok(SensorFrame(upper, forearm))
    }

    fun parse(text: String): FrameResult = parse(text.toByteArray(Charsets.UTF_8))

    /**
     * Rust's `str::parse::<f64>` accepts decimal and exponent forms plus `inf`/`nan`
     * (rejected afterwards as non-finite). It rejects hex and Java-only suffixes
     * such as `1d` or `1f`, which [String.toDoubleOrNull] would accept.
     */
    private fun parseRustF64(s: String): Double? {
        if (s.isEmpty()) return null
        val unsigned = s.lowercase().removePrefix("+").removePrefix("-")
        if (unsigned == "inf" || unsigned == "infinity") return Double.POSITIVE_INFINITY
        if (unsigned == "nan") return Double.NaN
        if (!rustFloat.matches(s)) return null
        return s.toDoubleOrNull()
    }

    /** Formats a frame in the firmware's wire format (used by the simulator). */
    fun encode(
        upper: Quat,
        forearm: Quat?,
    ): String {
        val f = forearm ?: Quat(0.0, 0.0, 0.0, 0.0)
        return listOf(upper.x, upper.y, upper.z, upper.w, f.x, f.y, f.z, f.w)
            .joinToString(",") { String.format(Locale.ROOT, "%.3f", it) }
    }
}

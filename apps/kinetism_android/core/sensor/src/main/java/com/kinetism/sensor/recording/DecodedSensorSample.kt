package com.kinetism.sensor.recording

import com.kinetism.domain.math.Quat
import java.util.UUID
import kotlin.math.abs

/**
 * A quaternion as the sensor sent it: wire order x, y, z, w, not normalized. All four
 * components are finite. A zero vector is how the firmware marks an absent sensor, and is kept
 * as sent.
 */
data class WireQuaternion(
    val x: Double,
    val y: Double,
    val z: Double,
    val w: Double,
) {
    init {
        require(x.isFinite() && y.isFinite() && z.isFinite() && w.isFinite()) { "wire quaternion must be finite" }
    }

    /** Same rule as the existing parser: `null` when the vector cannot be normalized. */
    fun normalized(): Quat? = Quat(w, x, y, z).normalized()
}

/**
 * One decoded reading. [wire] holds the original measurements; [normalized] holds the unit
 * quaternions the tracker uses (domain order w, x, y, z). An absent sensor is `null` in both:
 * never an identity quaternion.
 */
data class DecodedSensorSample(
    val recordingId: UUID,
    val packetId: Long,
    val sampleIndex: Int,
    val receivedAtNanos: Long,
    val wire: PerSensor<WireQuaternion>,
    val normalized: PerSensor<Quat>,
    val acquisition: PerSensor<AcquisitionTimestamp> = PerSensor(),
    val sensorSequence: PerSensor<Long> = PerSensor(),
    val synchronization: SensorSynchronization = SensorSynchronization.UNKNOWN,
    val accuracy: PerSensor<SensorAccuracy> = PerSensor(),
    val inertial: PerSensor<InertialReading> = PerSensor(),
) {
    init {
        require(packetId >= 0) { "packet id must not be negative" }
        require(sampleIndex >= 0) { "sample index must not be negative" }
        require(receivedAtNanos >= 0) { "receive time must not be negative" }
        require((sensorSequence.upper ?: 0) >= 0 && (sensorSequence.forearm ?: 0) >= 0) { "sensor sequence must not be negative" }
        requireConsistent("upper", wire.upper, normalized.upper)
        requireConsistent("forearm", wire.forearm, normalized.forearm)
        require(!normalized.isEmpty) { "a decoded sample needs at least one orientation" }
    }

    private fun requireConsistent(
        name: String,
        wire: WireQuaternion?,
        normalized: Quat?,
    ) {
        if (normalized == null) return
        requireNotNull(wire) { "$name normalized orientation has no wire measurement" }
        val expected = requireNotNull(wire.normalized()) { "$name wire value cannot be normalized" }
        require(near(expected, normalized)) { "$name normalized orientation does not match its wire measurement" }
    }

    private fun near(
        a: Quat,
        b: Quat,
    ) = abs(a.w - b.w) < EPS && abs(a.x - b.x) < EPS && abs(a.y - b.y) < EPS && abs(a.z - b.z) < EPS

    private companion object {
        const val EPS = 1e-9
    }
}

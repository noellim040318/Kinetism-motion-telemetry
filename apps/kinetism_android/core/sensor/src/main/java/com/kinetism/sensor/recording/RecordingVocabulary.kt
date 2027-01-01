package com.kinetism.sensor.recording

import com.kinetism.domain.math.Vec3
import java.util.UUID

/*
 * Shared vocabulary of the research recording models. Plain immutable data only: no file
 * writing, no recording engine, no network. `Side`, `Movement`, `Assistance`, `Source` and
 * `Quat` are reused from `core:domain`.
 */

/** Why a recording was started. */
enum class RecordingTrigger {
    MANUAL_RESEARCH,
    CLINICAL_ASSESSMENT,
    HOME_ASSESSMENT,
    EXERCISE_SESSION,
    REHABILITATION_GAME,
}

/**
 * What kind of data this is. Fixed at creation so synthetic or test data can never pass for
 * clinical data, and routine care is not research.
 */
enum class DataOrigin {
    ENGINEERING_TEST,
    SYNTHETIC,
    AUTHORIZED_RESEARCH,
    ROUTINE_CLINICAL_CARE,
    ;

    /** Test and synthetic data never describe a real person. */
    val isArtificial: Boolean get() = this == ENGINEERING_TEST || this == SYNTHETIC
}

enum class RecordingPurpose {
    MMT_STRENGTH_RESEARCH,
    PNF_RECOMMENDATION_RESEARCH,
    OUTCOME_MONITORING,
    EXERCISE_CAPTURE,
    GAME_CAPTURE,
    ENGINEERING,
}

enum class MovementType {
    ACTIVE,
    ACTIVE_ASSISTED,
    PASSIVE,
    ISOMETRIC,
}

enum class GravityCondition {
    ANTI_GRAVITY,
    GRAVITY_ELIMINATED,
}

/**
 * An opaque reference for non-participant identifiers (consent id, assessment id, version tag).
 * Never for participants: use [ParticipantRef].
 * Letters, digits, `.`, `_`, `-`, `+` only, 1..64 characters: no spaces and no `@`, so a name or
 * an e-mail address cannot be stored in one by accident.
 */
@JvmInline
value class OpaqueRef(
    val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "reference must be 1-64 characters of letters, digits . _ - +" }
    }

    override fun toString(): String = value

    private companion object {
        val PATTERN = Regex("^[A-Za-z0-9._+-]{1,64}$")
    }
}

/**
 * Pseudonymous research participant reference: an application-generated random (version 4)
 * UUID and nothing else. It cannot hold a name, phone number or e-mail address. The link from
 * a participant to a real person lives outside the exportable data.
 */
@JvmInline
value class ParticipantRef(
    val value: UUID,
) {
    init {
        require(value.version() == 4) { "participant reference must be a random (version 4) UUID" }
    }

    override fun toString(): String = value.toString()

    companion object {
        private val CANONICAL = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        /** A new random reference. The only way the app creates one. */
        fun generate(): ParticipantRef = ParticipantRef(UUID.randomUUID())

        /** Reads a stored reference. Only the canonical 36-character UUID text is accepted. */
        fun parse(text: String): ParticipantRef {
            require(CANONICAL.matches(text)) { "participant reference must be a canonical UUID" }
            return ParticipantRef(UUID.fromString(text))
        }
    }
}

/** The same kind of value for the upper-arm and the forearm sensor. A missing sensor is `null`. */
data class PerSensor<out T : Any>(
    val upper: T? = null,
    val forearm: T? = null,
) {
    val isEmpty: Boolean get() = upper == null && forearm == null
}

/** Clock a sensor-side timestamp is counted on. Never mixed with the phone's receive clock. */
enum class TimeBase {
    SENSOR_MILLIS_SINCE_BOOT,
    SENSOR_MICROS_SINCE_BOOT,
    UTC_EPOCH_MILLIS,
}

/** A timestamp taken by the sensor, tagged with its time base. */
data class AcquisitionTimestamp(
    val value: Long,
    val base: TimeBase,
) {
    init {
        require(value >= 0) { "acquisition timestamp must not be negative" }
    }
}

/** Whether the two sensors' acquisition times are aligned. Both being present proves nothing. */
enum class SyncStatus {
    UNKNOWN,
    SYNCHRONIZED,
    UNSYNCHRONIZED,
}

data class SensorSynchronization(
    val status: SyncStatus = SyncStatus.UNKNOWN,
    /** Forearm clock minus upper-arm clock, when measured. */
    val offsetNanos: Long? = null,
    val errorBoundNanos: Long? = null,
) {
    init {
        require(status != SyncStatus.UNKNOWN || (offsetNanos == null && errorBoundNanos == null)) {
            "unknown synchronization cannot carry an offset or error"
        }
        require(errorBoundNanos == null || errorBoundNanos >= 0) { "synchronization error must not be negative" }
    }

    companion object {
        val UNKNOWN = SensorSynchronization()
    }
}

/** Accelerometer and gyroscope reading of one sensor, reserved for future firmware. */
data class InertialReading(
    /** m/s². */
    val accel: Vec3? = null,
    /** rad/s. */
    val gyro: Vec3? = null,
)

enum class SensorAccuracy {
    UNRELIABLE,
    LOW,
    MEDIUM,
    HIGH,
}

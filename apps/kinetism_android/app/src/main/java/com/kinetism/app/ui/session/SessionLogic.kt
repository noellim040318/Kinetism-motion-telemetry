package com.kinetism.app.ui.session

import com.kinetism.data.backend.PatientChanges
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.repo.AttemptUpload
import com.kinetism.domain.clinical.Anthropometrics
import com.kinetism.domain.clinical.GradeZone
import com.kinetism.domain.clinical.GradingInput
import com.kinetism.domain.clinical.MmtResult
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.PHONE_APP_DEFAULT_ACCEL_G
import com.kinetism.domain.clinical.RuleBasedGrader
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.clinical.gradeZones
import com.kinetism.domain.clinical.zoneOf
import com.kinetism.domain.kinematics.ArmPose
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.Source
import com.kinetism.domain.sensor.Udp
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToLong

/*
 * Pure rules of the sensor and assessment screens (desktop `ui/measure.rs`, `ui/testflow.rs`,
 * the status bar of `app.rs` and the README troubleshooting table).
 */

// ---- Sensor status

enum class StatusLevel { IDLE, BUSY, LIVE, SIMULATED, WARN, ERROR }

/** The sensor link in words for the caregiver: a title, facts and what to do about problems. */
data class SensorStatus(
    val title: String,
    val level: StatusLevel,
    val details: List<String>,
    val hints: List<String>,
)

/** Rate shown for a stream: the Wi-Fi board's own sample rate when it reports one. */
private fun rateText(stats: LinkStats): String = String.format(Locale.ROOT, "%.0f Hz", stats.deviceRateHz ?: stats.rateHz)

fun sensorStatus(
    source: Source,
    state: LinkState,
    stats: LinkStats,
    localIps: List<String> = emptyList(),
    udpPort: Int = Udp.DEFAULT_PORT,
): SensorStatus {
    val upperMissing = stats.packets > 0 && !stats.upperPresent && source != Source.SIMULATOR
    val title =
        when (state) {
            LinkState.Idle -> "Sensor not connected"
            LinkState.Scanning -> "Scanning for Physio_A…"
            is LinkState.Connecting -> "Connecting ${state.name}…"
            is LinkState.Streaming -> "${state.name} · ${rateText(stats)}"
            is LinkState.NoData -> "${state.name} connected · no readings"
            is LinkState.Reconnecting -> "Reconnecting: ${state.reason}"
            is LinkState.Listening -> "Wi-Fi: waiting for packets (${state.label})"
            LinkState.Simulated -> if (stats.rateHz > 0f) "Simulator · ${rateText(stats)}" else "Simulator (virtual arm)"
            is LinkState.Error -> "Sensor error"
        }
    val level =
        when (state) {
            LinkState.Idle -> StatusLevel.IDLE
            LinkState.Scanning, is LinkState.Connecting, is LinkState.Reconnecting, is LinkState.Listening -> StatusLevel.BUSY
            is LinkState.Streaming -> if (upperMissing) StatusLevel.WARN else StatusLevel.LIVE
            is LinkState.NoData -> StatusLevel.WARN
            LinkState.Simulated -> StatusLevel.SIMULATED
            is LinkState.Error -> StatusLevel.ERROR
        }
    val details =
        buildList {
            when {
                state == LinkState.Idle -> {}

                source == Source.SIMULATOR -> {
                    add("Simulated upper arm and forearm: a virtual arm, not a real sensor")
                }

                stats.packets == 0L -> {
                    if (state.isLive()) add("No sensor data yet")
                }

                source == Source.WIFI -> {
                    val battery = stats.batteryPercent?.let { " · battery $it%" }.orEmpty()
                    val accuracy = stats.accuracy?.let { " · accuracy $it/3" }.orEmpty()
                    add("Wi-Fi IMU (upper arm)$battery$accuracy")
                }

                !stats.upperPresent -> {
                    add("Upper-arm IMU (master) not reporting · Forearm ${if (stats.forearmPresent) "✓" else "missing"}")
                }

                stats.forearmPresent -> {
                    add("Upper arm ✓  Forearm ✓")
                }

                else -> {
                    add("Upper arm ✓  Forearm sensor missing (shoulder still works)")
                }
            }
            if (source == Source.WIFI) stats.wifiSender?.let { add("Board $it") }
            if (stats.packets > 0 || stats.invalidPackets > 0) add("${stats.packets} packets · ${stats.invalidPackets} invalid")
        }
    val ip = localIps.firstOrNull() ?: "this phone's IP address"
    val hints =
        buildList {
            when (state) {
                is LinkState.Error -> {
                    add(state.message)
                    errorHint(state.message)?.let(::add)
                }

                LinkState.Scanning -> {
                    add("Switch the sensor on. A sensor connected to another app stops advertising: disconnect it there first.")
                }

                is LinkState.NoData -> {
                    add(
                        "${state.name} accepted the connection but sends no readings: its IMU is not reporting and no forearm data reaches it. " +
                            "Switch the sensor off and on. If it persists, check the master's IMU wiring (serial log 'bno1_ok=0') and that the slave LED is solid (synced).",
                    )
                }

                is LinkState.Reconnecting -> {
                    add("Keep the sensor switched on and close to the phone.")
                }

                is LinkState.Listening -> {
                    add(
                        "No KIN1 packets yet. Check that the Wi-Fi sensor is switched on and joined the same Wi-Fi network as this phone, " +
                            "and that its UDP_HOST is $ip (port $udpPort). Guest networks that keep devices apart, or a VPN on the phone, also block the packets.",
                    )
                }

                else -> {}
            }
            if (upperMissing) {
                add("The upper-arm (master) sensor sends no orientation, so calibration cannot start. Check its IMU wiring and power-cycle it.")
            } else if (source == Source.BLUETOOTH && stats.packets > 0 && !stats.forearmPresent && state is LinkState.Streaming) {
                add("Forearm sensor missing: the slave has not synced to the master. Shoulder abduction still works; elbow flexion needs it.")
            }
            if (stats.invalidPackets > 0) {
                val last = stats.lastInvalid?.let { " Last: $it." }.orEmpty()
                add(
                    "Some packets were invalid: the firmware must send 8 comma-separated values (Bluetooth) or 64-byte KIN1 packets (Wi-Fi).$last",
                )
            }
        }
    return SensorStatus(title, level, details, hints)
}

/** What to do about a link error (README troubleshooting), if the error is a known one. */
private fun errorHint(message: String): String? {
    val text = message.lowercase(Locale.ROOT)
    return when {
        "not found" in text -> "Switch the master on and disconnect any other app connected to Physio_A. Check that Bluetooth is on."
        "udp port" in text -> "Another program uses the port: close it, or change the port in Settings (and UDP_PORT in the firmware)."
        "bluetooth is off" in text -> "Turn Bluetooth on in the phone's settings, then connect again."
        else -> null
    }
}

/** The firmware's `UDP_HOST` must be one of these. */
fun udpHostHint(
    localIps: List<String>,
    port: Int,
): String = if (localIps.isEmpty()) {
    "Connect this phone to the same Wi-Fi network as the sensor to see its address."
} else {
    "Set UDP_HOST in the sensor firmware to this address: ${localIps.joinToString(" or ")} (UDP port $port)."
}

/**
 * Quality saved with a measurement (`sensor_quality`): the link's rate, invalid packets and
 * the Wi-Fi board's own accuracy. The simulator is not a sensor: unknown.
 */
fun sensorQuality(
    source: Source,
    stats: LinkStats,
): String {
    if (source == Source.SIMULATOR || source == Source.NONE || stats.packets == 0L) return QUALITY_UNKNOWN
    val total = stats.packets + stats.invalidPackets
    val invalidShare = if (total > 0) stats.invalidPackets.toDouble() / total else 0.0
    val accuracy = stats.accuracy
    return when {
        invalidShare > 0.2 || stats.rateHz < 8f || (accuracy != null && accuracy <= 1) -> QUALITY_POOR
        invalidShare > 0.05 || stats.rateHz < 15f || accuracy == 2 -> QUALITY_DEGRADED
        else -> QUALITY_GOOD
    }
}

const val QUALITY_GOOD = "good"
const val QUALITY_DEGRADED = "degraded"
const val QUALITY_POOR = "poor"
const val QUALITY_UNKNOWN = "unknown"

/** Simulator data is never saved as patient data, except in the demo (desktop `practice_only`). */
fun practiceOnly(
    simulated: Boolean,
    isDemo: Boolean,
): Boolean = simulated && !isDemo

// ---- Posture

/**
 * Compensation warnings during shoulder abduction (desktop thresholds): a bent elbow shortens
 * the lever; drifting forward or backward leaves the side plane.
 */
fun postureWarnings(pose: ArmPose?): List<String> {
    if (pose == null) return emptyList()
    return buildList {
        pose.elbowFlexionDeg?.takeIf { it > 30.0 }?.let { add("Straighten the elbow (${degrees(it)} bent)") }
        pose.planeDeg?.let { plane ->
            if (plane > 40.0) {
                add("Arm drifting forward (${degrees(plane)}): keep it out to the side")
            } else if (plane < -30.0) {
                add("Arm moving behind the body")
            }
        }
    }
}

/** What the patient does in each test, in one short line under the live grade fan (desktop `testflow::instructions`, shortened). */
fun movementCue(movement: Movement): String = when (movement) {
    Movement.SHOULDER_ABDUCTION -> "Elbow straight: lift out to the side, then lower slowly."
    Movement.ELBOW_FLEXION -> "Upper arm by your side: bend the elbow, then lower slowly."
}

// ---- The MMT test

/**
 * The check Today's flow starts with, as the desktop's "START YOUR DAY": test 1 the shoulder,
 * test 2 the elbow, then the results. Route key of [com.kinetism.app.ui.nav.AssessRoute].
 */
const val MMT_TEST = "mmt_test"

/** The tests a check runs, in order: both for [MMT_TEST], else its one movement; none when unknown. */
fun testQueue(key: String): List<Movement> = if (key == MMT_TEST) listOf(Movement.SHOULDER_ABDUCTION, Movement.ELBOW_FLEXION) else listOfNotNull(Movement.fromKey(key))

/** A test's short name for buttons ("Next: elbow test"). */
fun testName(movement: Movement): String = when (movement) {
    Movement.SHOULDER_ABDUCTION -> "shoulder test"
    Movement.ELBOW_FLEXION -> "elbow test"
}

// ---- Arm sizes

/** The patient's saved arm sizes, when all three are known. */
fun savedArm(patient: PatientRow): Anthropometrics? {
    val bicep = patient.bicepCm ?: return null
    val forearm = patient.forearmCm ?: return null
    val length = patient.armLengthCm ?: return null
    return Anthropometrics(bicep, forearm, length)
}

/** A typed size in cm, to one decimal as the database stores it; blank or unreadable is NaN, which validation refuses. */
fun parseCm(text: String): Double {
    val value = text.trim().replace(',', '.').toDoubleOrNull() ?: return Double.NaN
    return if (value.isFinite()) (value * 10.0).roundToLong() / 10.0 else Double.NaN
}

fun formatCm(value: Double?): String = value?.takeIf { it.isFinite() }?.let { String.format(Locale.ROOT, "%.1f", it) }.orEmpty()

/** A size to read, not to edit: "28" for a whole centimetre, else "24.5". */
fun shortCm(value: Double): String = formatCm(value).removeSuffix(".0")

/**
 * What starting a measurement saves on the patient (desktop `patient_after_setup`), or `null`
 * when nothing changes. The measured side becomes the affected side only when none is set;
 * arm sizes are saved only for the affected arm or when none are saved, so a baseline on the
 * healthy arm overwrites neither.
 */
fun patientArmChanges(
    patient: PatientRow,
    measured: Side,
    arm: Anthropometrics,
): PatientChanges? {
    val affected = patient.affectedSide?.let(Side::fromKey)
    val saved = savedArm(patient)
    val saveArm = (measured == (affected ?: measured) || saved == null) && saved != arm
    if (affected != null && !saveArm) return null
    return PatientChanges(
        affectedSide = if (affected == null) measured.key else null,
        bicepCm = if (saveArm) arm.bicepCm else null,
        forearmCm = if (saveArm) arm.forearmCm else null,
        armLengthCm = if (saveArm) arm.armLengthCm else null,
    )
}

// ---- Attempts

/** One captured attempt, judged at its peak: the peak angle and the arm's posture at that moment. */
data class AttemptMeasure(
    val movement: Movement,
    val side: Side,
    val peakDeg: Double,
    val peakPose: ArmPose?,
    val romDeg: Double,
    val durationS: Double,
    val arm: Anthropometrics,
) {
    /** The phone app's elbow force model at the peak: a load estimate, not muscle force. */
    val forceN: Double get() = arm.elbowForceNewtons(peakDeg, PHONE_APP_DEFAULT_ACCEL_G)

    /** Gravitational shoulder torque at the peak (estimate); shoulder abduction only. */
    val torqueNm: Double? get() = if (movement == Movement.SHOULDER_ABDUCTION) arm.shoulderTorqueNm(peakDeg) else null
}

/** The provisional grade, judged at the peak (desktop `Attempt::grade`). */
fun gradeAttempt(measure: AttemptMeasure): MmtResult = RuleBasedGrader.grade(
    GradingInput(
        movement = measure.movement,
        peakAngleDeg = measure.peakDeg,
        elbowFlexionDeg = measure.peakPose?.elbowFlexionDeg,
        planeDeg = measure.peakPose?.planeDeg,
        forceN = measure.forceN,
        arm = measure.arm,
    ),
)

/**
 * The live grade fan's zones: the grade a clean peak at each angle earns, exactly as Record
 * grades it ([gradeAttempt]; the elbow's also depends on the arm's size).
 */
fun liveGradeZones(
    movement: Movement,
    arm: Anthropometrics,
): List<GradeZone> = gradeZones { angle ->
    gradeAttempt(AttemptMeasure(movement, Side.DEFAULT, angle, peakPose = null, romDeg = angle, durationS = 0.0, arm = arm)).grade
}

/** What the grade fan shows, for a screen reader: the zones, where the arm is now and the zone this try reached. */
fun fanDescription(
    movement: Movement,
    zones: List<GradeZone>,
    currentDeg: Double?,
    peakDeg: Double,
): String {
    val limb = if (movement == Movement.SHOULDER_ABDUCTION) "arm" else "forearm"
    return buildString {
        append("Grade zones ${zones.joinToString(", ") { it.grade.toString() }}, from the $limb down to straight up. ")
        val now = currentDeg?.let { zones.zoneOf(it) }
        append(if (now != null) "Now in the grade ${now.grade} zone." else "No live data.")
        if (peakDeg > 0.5) zones.zoneOf(peakDeg)?.let { append(" This try reached the grade ${it.grade} zone.") }
        if (movement == Movement.SHOULDER_ABDUCTION) append(" Grades 4 and 5 are tested by your physiotherapist.")
    }
}

/** The assessment and its measurement, sharing one client id, as the outbox uploads them. */
fun attemptUpload(
    clientId: String,
    patientId: String,
    measure: AttemptMeasure,
    result: MmtResult,
    sensorQuality: String,
    simulated: Boolean,
    at: Instant,
): AttemptUpload {
    val time = Timestamps.format(at)
    val torque = measure.torqueNm
    return AttemptUpload(
        assessment =
        MmtAssessmentRow(
            clientId = clientId,
            patientId = patientId,
            side = measure.side.key,
            movement = measure.movement.key,
            assessedAt = time,
            testPosition = MmtAssessmentRow.TEST_POSITION_AGAINST_GRAVITY,
            provisionalGrade = result.grade,
            gradingMethod = RuleBasedGrader.name,
            gradingVersion = RuleBasedGrader.version,
        ),
        measurement =
        MeasurementRow(
            clientId = clientId,
            patientId = patientId,
            movement = measure.movement.key,
            side = measure.side.key,
            peakAngleDeg = round2(measure.peakDeg.coerceIn(-180.0, 360.0)),
            romDeg = round2(measure.romDeg.coerceIn(0.0, 360.0)),
            durationS = round2(measure.durationS.coerceAtLeast(0.0)),
            sensorQuality = sensorQuality,
            dataSource = if (simulated) MeasurementRow.DATA_SOURCE_SIMULATOR else MeasurementRow.DATA_SOURCE_LIVE,
            testPosition = MmtAssessmentRow.TEST_POSITION_AGAINST_GRAVITY,
            torqueEstimateNm = torque,
            torqueMethod = torque?.let { MeasurementRow.TORQUE_METHOD },
            recordedAt = time,
        ),
    )
}

/**
 * Why a provisional grade needs the physiotherapist: sensors cannot tell grade 0 from 1
 * (palpation) or test grades 4 and 5 (manual resistance).
 */
fun physioNote(result: MmtResult): String? = when {
    result.grade <= 1 -> "Grades 0 and 1 are told apart by touch: your physiotherapist decides."
    result.grade >= 4 -> "Grades 4 and 5 need manual resistance: only your physiotherapist can test and confirm them."
    result.needsPhysioConfirmation -> "You reached the test range. Grades 4 and 5 need manual resistance: your physiotherapist tests and confirms them."
    else -> null
}

/** An attempt recorded in this session, as the screen lists it. */
data class SessionAttempt(
    val number: Int,
    val clientId: String,
    val measure: AttemptMeasure,
    val result: MmtResult,
    /** Simulator data in a real account: shown, never saved. */
    val practice: Boolean,
    /** Written to this phone (and queued for upload). */
    val saved: Boolean = false,
    val saveError: String? = null,
    /** Saved into the demo, which uploads nothing. */
    val demo: Boolean = false,
)

/** Where a recorded attempt is, in plain words, and whether that is the good state. */
fun attemptSaveText(
    attempt: SessionAttempt,
    queued: Boolean,
    refusedBecause: String?,
): Pair<String, Boolean> = when {
    attempt.practice -> "Simulator: practice only, not saved" to false
    attempt.saveError != null -> "Not saved: ${attempt.saveError}" to false
    !attempt.saved -> "Saving…" to false
    attempt.demo -> "Saved in this demo only, not sent" to true
    refusedBecause != null -> "Saved on this phone only: the server refused it ($refusedBecause)" to false
    queued -> "Saved on this phone, waiting to upload" to false
    else -> "Uploaded for your physiotherapist" to true
}

/** Highest provisional grade of the session's attempts. */
fun bestProvisional(attempts: List<SessionAttempt>): Int? = attempts.maxOfOrNull { it.result.grade }

// ---- Formatting

fun degrees(
    value: Double,
    decimals: Int = 0,
): String = String.format(Locale.ROOT, "%.${decimals}f°", value)

private fun round2(value: Double): Double = (value * 100.0).roundToLong() / 100.0

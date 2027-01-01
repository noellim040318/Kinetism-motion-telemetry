package com.kinetism.app.ui.session

import com.kinetism.app.recording.FileCheck
import com.kinetism.domain.kinematics.LIVE_DATA_SECONDS
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.RecordingOutcome
import com.kinetism.sensor.recording.RecordingRejection
import java.util.Locale
import kotlin.math.floor

/* The words of the engineering recording panel, apart from Compose so they can be tested. */

const val UNKNOWN = "—"

/** What one sensor is doing right now. It never comes from a recording's cumulative counts. */
enum class SensorAvailability(
    val text: String,
) {
    REPORTING("Reporting"),
    NOT_REPORTING("Not reporting"),
    WAITING("Waiting for measurements"),
    STALE("No recent data"),
    DISCONNECTED("Disconnected"),
}

/**
 * [present] is whether the newest frame carried the sensor, [ageNanos] how long ago that frame
 * arrived. A link that is up says nothing about either sensor.
 */
fun sensorAvailability(
    source: Source,
    expected: Source,
    state: LinkState,
    present: Boolean,
    ageNanos: Long?,
): SensorAvailability = when {
    source != expected || !(state.isLive() || state is LinkState.NoData) -> SensorAvailability.DISCONNECTED
    ageNanos == null -> SensorAvailability.WAITING
    ageNanos > LIVE_DATA_SECONDS * 1e9 -> SensorAvailability.STALE
    present -> SensorAvailability.REPORTING
    else -> SensorAvailability.NOT_REPORTING
}

data class SensorsNow(
    val upper: SensorAvailability,
    val forearm: SensorAvailability,
)

fun sensorsNow(
    source: Source,
    expected: Source,
    state: LinkState,
    stats: LinkStats,
    ageNanos: Long?,
) = SensorsNow(
    sensorAvailability(source, expected, state, stats.upperPresent, ageNanos),
    sensorAvailability(source, expected, state, stats.forearmPresent, ageNanos),
)

/** How long ago this link last delivered a notification, or a paired frame. */
fun arrivalText(
    source: Source,
    expected: Source,
    state: LinkState,
    ageNanos: Long?,
): String = when {
    source != expected || !(state.isLive() || state is LinkState.NoData) -> "Disconnected"
    ageNanos == null -> "None yet"
    ageNanos > LIVE_DATA_SECONDS * 1e9 -> "Silent for ${secondsText(ageNanos)}"
    else -> "${secondsText(ageNanos)} ago"
}

/** The warning while exactly one sensor reports. Both sensors are needed for the elbow. */
fun oneSensorText(upperReports: Boolean): String {
    val missing = if (upperReports) "Forearm" else "Upper-arm"
    val kept = if (upperReports) "upper-arm" else "forearm"
    return "$missing measurement unavailable, so elbow movement cannot be measured. " +
        "Recording still keeps the $kept readings. Check the ${missing.lowercase()} sensor's power and pairing."
}

const val RETENTION_TEXT =
    "Files stay on this phone after you leave the demo, sign out or restart the app. " +
        "Uninstalling Kinetism or clearing its storage deletes them."

fun connectionText(
    source: Source,
    expected: Source,
    state: LinkState,
): String = when {
    source != expected -> "Not connected"
    state is LinkState.Streaming -> "Connected"
    state is LinkState.NoData -> "Connected, no readings"
    state == LinkState.Simulated -> "Simulator running"
    state == LinkState.Scanning -> "Scanning"
    state is LinkState.Connecting -> "Connecting"
    state is LinkState.Reconnecting -> "Reconnecting"
    state is LinkState.Error -> "Connection failed"
    else -> "Not connected"
}

fun sourceText(source: Source) = when (source) {
    Source.BLUETOOTH -> "Bluetooth · Physio_A"
    Source.SIMULATOR -> "Simulator"
    Source.WIFI -> "Wi-Fi"
    Source.NONE -> "None"
}

/** Rounded down, so an incomplete share never reads as 100 %. */
fun percentText(percent: Double?): String = if (percent == null) UNKNOWN else String.format(Locale.ROOT, "%.1f %%", floor(percent * 10) / 10)

fun rateText(hz: Double?): String = when {
    hz == null -> UNKNOWN
    hz > 0.0 && hz < 0.1 -> "<0.1 Hz"
    else -> String.format(Locale.ROOT, "%.1f Hz", hz)
}

fun secondsText(nanos: Long?): String = if (nanos == null) UNKNOWN else String.format(Locale.ROOT, "%.1f s", nanos / 1e9)

fun countText(count: Long?): String = count?.toString() ?: UNKNOWN

fun phaseText(phase: ControllerPhase) = when (phase) {
    ControllerPhase.IDLE -> "Not recording"
    ControllerPhase.STARTING -> "Starting"
    ControllerPhase.ACTIVE -> "Recording"
    ControllerPhase.FINALIZING -> "Finalizing: saving files"
}

/** Integrity of the files only: neither that the recording completed nor how good it is. */
fun fileCheckText(
    outcome: RecordingOutcome,
    check: FileCheck?,
): String = when {
    check == null -> "Checking the files…"

    !check.found -> "No files were found for this recording."

    !check.verified -> "Files kept, not verified: ${check.problems.joinToString { it.name }}"

    outcome.succeeded -> "Files saved on this phone and verified."

    else -> "Partial files kept and verified. The recording is not complete."
}

fun rejectionText(reason: RecordingRejection) = when (reason) {
    RecordingRejection.DISPOSED -> "The recorder has been shut down."
    RecordingRejection.BUILD_NOT_ELIGIBLE -> "This build cannot record."
    RecordingRejection.NOT_ENABLED -> "Engineering recording is off."
    RecordingRejection.RESEARCH_NOT_AVAILABLE -> "Research recording is not available."
    RecordingRejection.CLINICAL_CAPTURE_NOT_AVAILABLE -> "Clinical capture is not available."
    RecordingRejection.NO_OWNER -> "Nobody is signed in."
    RecordingRejection.DEMO_ACCOUNT_REQUIRED -> "Only the demo account can record."
    RecordingRejection.MODE_MISMATCH -> "The engineering mode does not match the sensor."
    RecordingRejection.NOT_FOREGROUND -> "Kinetism is not in the foreground."
    RecordingRejection.UNSUPPORTED_SOURCE -> "This sensor cannot be recorded."
    RecordingRejection.SOURCE_MISMATCH -> "The chosen sensor is not connected."
    RecordingRejection.HARDWARE_NOT_APPROVED -> "Hardware recording is not approved."
    RecordingRejection.BUSY -> "The previous recording is still being saved."
    RecordingRejection.START_INVALIDATED -> "The recording was cancelled while starting."
    RecordingRejection.SINK_OPEN_FAILED -> "The recording files could not be created."
    RecordingRejection.OUTPUT_UNAVAILABLE -> "Storage is not responding. Restart the app."
}

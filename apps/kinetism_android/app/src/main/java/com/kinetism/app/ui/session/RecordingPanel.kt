package com.kinetism.app.ui.session

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.kinetism.app.recording.EngineeringRecording
import com.kinetism.app.recording.FileCheck
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.SensorHub
import com.kinetism.sensor.recording.AndroidRecordingClock
import com.kinetism.sensor.recording.ControllerPhase
import com.kinetism.sensor.recording.EngineeringScope
import com.kinetism.sensor.recording.RecordingController
import com.kinetism.sensor.recording.RecordingOutcome
import com.kinetism.sensor.recording.RecordingQuality
import com.kinetism.sensor.recording.RecordingStats
import com.kinetism.sensor.recording.liveQuality
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import com.kinetism.ui.theme.KinType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** How often the panel looks again: often enough to see silence, far below the sensor's rate. */
private const val REFRESH_MILLIS = 500L

/** The engineering mode choice on Me. Shown only in debug builds to the demo account. */
@Composable
fun EngineeringSettingsCard(engineering: EngineeringRecording) {
    val controller by engineering.controller.collectAsStateWithLifecycle()
    val state = controller?.state?.collectAsStateWithLifecycle()?.value
    val scope = state?.engineeringScope
    val idle = state == null || state.phase == ControllerPhase.IDLE
    var confirming by rememberSaveable { mutableStateOf(false) }
    KCard {
        SectionHeader("Engineering recording", eyebrow = "Debug build, demo only")
        Text(
            "Records to this phone only. Off again after a restart. $RETENTION_TEXT",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Muted,
        )
        Column(Modifier.selectableGroup()) {
            Choice("Off", scope == null, idle) { engineering.disable() }
            Choice("Synthetic simulator", scope == EngineeringScope.SIMULATOR_ONLY, idle) { engineering.enable() }
            Choice("Physical hardware bench test", scope == EngineeringScope.NON_PARTICIPANT_HARDWARE, idle) {
                if (scope != EngineeringScope.NON_PARTICIPANT_HARDWARE) confirming = true
            }
        }
        if (!idle) Text("Stop the recording before changing the mode.", style = MaterialTheme.typography.bodySmall, color = Kin.Warn)
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Physical hardware bench test?") },
            text = {
                Text(
                    "For non-participant bench tests only: the sensors must not be worn by a patient or research participant. " +
                        "Raw Bluetooth readings are saved on this phone, never uploaded and never used for training. " +
                        "Recording starts only when you press Start recording.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    engineering.enable(EngineeringScope.NON_PARTICIPANT_HARDWARE)
                }) { Text("Enable bench test") }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}

/**
 * Sensor state, start, stop and the last result. It collects the recorder's counters and polls
 * the link itself, so their updates recompose only this card.
 */
@Composable
fun RecordingPanel(
    engineering: EngineeringRecording,
    controller: RecordingController,
    hub: SensorHub,
) {
    val state by controller.state.collectAsStateWithLifecycle()
    val scope = state.engineeringScope ?: return
    val physical = scope == EngineeringScope.NON_PARTICIPANT_HARDWARE
    val expected = if (physical) Source.BLUETOOTH else Source.SIMULATOR
    var movement by rememberSaveable { mutableStateOf<Movement?>(null) }
    var details by rememberSaveable { mutableStateOf(false) }
    val now by rememberLinkNow(hub, expected)
    KCard {
        SectionHeader("Recording")
        Spacer(Modifier.height(6.dp))
        if (physical) Pill("PHYSICAL BENCH TEST", tone = Tone.INFO) else Pill("SYNTHETIC DATA", tone = Tone.WARN)
        Spacer(Modifier.height(8.dp))
        KeyValue("Source", sourceText(now.source))
        KeyValue(if (physical) "Bluetooth" else "Simulator", now.connection)
        SensorRow("Upper arm", now.sensors.upper)
        SensorRow("Forearm", now.sensors.forearm)
        KeyValue("Last notification", now.lastNotification)
        KeyValue("Last paired frame", now.lastPaired)
        val upper = now.sensors.upper == SensorAvailability.REPORTING
        val forearm = now.sensors.forearm == SensorAvailability.REPORTING
        if (upper != forearm) {
            Banner(oneSensorText(upper), tone = Tone.WARN)
        }
        KeyValue("Status", phaseText(state.phase))
        if (state.phase == ControllerPhase.IDLE) {
            Column(Modifier.selectableGroup()) {
                Choice("Movement not specified", movement == null) { movement = null }
                Choice(Movement.ELBOW_FLEXION.label, movement == Movement.ELBOW_FLEXION) { movement = Movement.ELBOW_FLEXION }
            }
            // The recorder's own source: for Bluetooth it is set only while a link is up.
            val connected = state.activeSource == expected
            SecondaryButton("Start recording", { engineering.start(movement, expected) }, Modifier.fillMaxWidth(), enabled = connected)
            if (!connected) {
                Text(
                    if (physical) "Connect the Bluetooth sensor below first." else "Start the simulator below first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Kin.Warn,
                )
            }
        } else {
            KeyValue("Movement", state.movement?.label ?: "Not specified")
            LiveCounters(controller, hub, state.recordingId?.toString(), state.startedAtNanos, details)
            SecondaryButton("Stop recording", engineering::stop, Modifier.fillMaxWidth(), enabled = state.phase == ControllerPhase.ACTIVE)
        }
        QuietButton(if (details) "Hide diagnostics" else "Show diagnostics", { details = !details })
        state.lastRejection?.let { Banner(rejectionText(it), tone = Tone.ERROR) }
        // Under a refused start, an earlier success would read as this attempt's result.
        state.lastOutcome?.takeIf { state.phase == ControllerPhase.IDLE && !state.lastOutcomeWithdrawn && state.lastRejection == null }?.let { outcome ->
            val check by engineering.fileCheck.collectAsStateWithLifecycle()
            Spacer(Modifier.height(12.dp))
            LastRecording(outcome, check?.takeIf { it.recordingId == outcome.recordingId }, details)
        }
    }
}

private data class LinkNow(
    val source: Source,
    val connection: String,
    val sensors: SensorsNow,
    val lastNotification: String,
    val lastPaired: String,
)

/** Polled, because silence changes what is shown without any new notification. */
@Composable
private fun rememberLinkNow(
    hub: SensorHub,
    expected: Source,
): androidx.compose.runtime.State<LinkNow> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun read(): LinkNow {
        val link = hub.link
        return link.atomically {
            LinkNow(
                source(),
                connectionText(source(), expected, state()),
                sensorsNow(source(), expected, state(), stats(), lastFrameAgeNanos()),
                arrivalText(source(), expected, state(), lastNotificationAgeNanos()),
                arrivalText(source(), expected, state(), lastPairedAgeNanos()),
            )
        }
    }
    return produceState(read(), hub, expected, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = read()
                delay(REFRESH_MILLIS)
            }
        }
    }
}

@Composable
private fun SensorRow(
    name: String,
    availability: SensorAvailability,
) {
    KeyValue("$name sensor", availability.text, valueColor = if (availability == SensorAvailability.REPORTING) Kin.Good else Kin.Warn)
}

@Composable
private fun Choice(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, enabled = enabled, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled, colors = RadioButtonDefaults.colors(selectedColor = Kin.Accent, unselectedColor = Kin.Muted))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

private class Live(
    val now: Long,
    val stats: RecordingStats,
    val tapFailures: Long,
)

private fun SensorHub.tapFailureCount() = tapDiagnostics.value.run { connectFailures + notificationFailures + lostFailures }

@Composable
private fun LiveCounters(
    controller: RecordingController,
    hub: SensorHub,
    recordingId: String?,
    startedAtNanos: Long?,
    details: Boolean,
) {
    val violationsBefore = remember(recordingId) { controller.producerViolations }
    val failuresBefore = remember(recordingId) { hub.tapFailureCount() }

    // Polled: time goes on and the counters settle while the sensor is silent.
    fun read() = Live(AndroidRecordingClock.monotonicNanos(), controller.snapshot(), hub.tapFailureCount())
    val live by produceState(read(), startedAtNanos, recordingId) {
        while (true) {
            value = read()
            delay(REFRESH_MILLIS)
        }
    }
    val current: RecordingStats = live.stats.takeIf { it.recordingId?.toString() == recordingId } ?: RecordingStats()
    val elapsed = startedAtNanos?.let { (live.now - it).coerceAtLeast(0) }
    val quality = current.copy(durationNanos = elapsed).liveQuality()
    KeyValue("Duration", secondsText(elapsed))
    KeyValue("Notifications received", current.received.toString())
    KeyValue("Decoded frames", current.decoded.toString())
    KeyValue("Observed receive rate", rateText(quality?.receivedNotificationHz))
    if (details) {
        Diagnostics(current, quality, controller.producerViolations - violationsBefore)
        KeyValue("Recording tap exceptions", (live.tapFailures - failuresBefore).toString())
    }
    recordingId?.let { RecordingIdText(it) }
}

/** Counts and shares as the recorder defines them; all are what this phone received. */
@Composable
private fun Diagnostics(
    stats: RecordingStats?,
    quality: RecordingQuality?,
    violations: Int,
) {
    KeyValue("Upper-arm readings", countText(stats?.upperReadings))
    KeyValue("Forearm readings", countText(stats?.forearmReadings))
    KeyValue("Frames with both sensors", countText(stats?.bothSensorFrames))
    KeyValue("Upper-arm availability", percentText(quality?.upperArmAvailabilityPercent))
    KeyValue("Forearm availability", percentText(quality?.forearmAvailabilityPercent))
    KeyValue("Paired coverage", percentText(quality?.pairedCoveragePercent))
    KeyValue("End-to-end paired yield", percentText(quality?.endToEndPairedYieldPercent))
    KeyValue("Decoding success", percentText(quality?.decodeSuccessPercent))
    KeyValue("Invalid notifications", percentText(quality?.invalidNotificationPercent))
    KeyValue("Malformed notifications", countText(stats?.malformed))
    KeyValue("Inconsistent notifications", countText(stats?.inconsistent))
    KeyValue("Local buffer drops", countText(stats?.bufferDrops))
    KeyValue("Producer violations", violations.toString())
    KeyValue("Processing errors", countText(stats?.processingErrors))
    KeyValue("Output errors", countText(stats?.outputErrors))
    KeyValue("Longest gap between notifications", secondsText(stats?.maxReceiveGapNanos))
}

@Composable
private fun LastRecording(
    outcome: RecordingOutcome,
    check: FileCheck?,
    details: Boolean,
) {
    val stats = outcome.stats
    val quality = outcome.quality
    Text("Last recording", style = MaterialTheme.typography.titleSmall)
    if (!outcome.succeeded) Banner("This recording is not complete: ${outcome.state.name.lowercase()}.", tone = Tone.WARN)
    KeyValue("Result", outcome.state.name, valueColor = if (outcome.succeeded) Kin.Good else Kin.Warn)
    outcome.reason?.let { KeyValue("Reason", it.name) }
    KeyValue("Data origin", outcome.origin?.name ?: UNKNOWN)
    KeyValue("Sensor source", sourceText(outcome.source))
    KeyValue("Movement", outcome.movement?.label ?: "Not specified")
    KeyValue("Quality", quality?.qualityStatus?.name ?: UNKNOWN)
    quality?.failureReasons?.takeIf { it.isNotEmpty() }?.let { reasons -> KeyValue("Quality reasons", reasons.joinToString { it.name }) }
    KeyValue("Transfer", "Local only, not uploaded")
    KeyValue("Duration", secondsText(stats?.durationNanos))
    KeyValue("Notifications received", countText(stats?.received))
    KeyValue("Decoded frames", countText(stats?.decoded))
    KeyValue("Observed receive rate", rateText(quality?.receivedNotificationHz))
    KeyValue("Input failures", outcome.inputFailures.toString())
    if (details) Diagnostics(stats, quality, outcome.producerViolations)
    RecordingIdText(outcome.recordingId.toString())
    when {
        check == null -> Text(fileCheckText(outcome, null), style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)

        else ->
            Banner(
                fileCheckText(outcome, check),
                tone = if (!check.found) {
                    Tone.ERROR
                } else if (check.verified && outcome.succeeded) {
                    Tone.GOOD
                } else {
                    Tone.WARN
                },
            )
    }
}

@Composable
private fun RecordingIdText(id: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(id) { mutableStateOf(false) }
    Text("Recording ID", style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
    Text(id, style = KinType.mono)
    QuietButton(if (copied) "Copied" else "Copy ID", {
        scope.launch { copied = runCatching { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("Recording ID", id))) }.isSuccess }
    })
}

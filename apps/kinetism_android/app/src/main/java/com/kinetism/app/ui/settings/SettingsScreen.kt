package com.kinetism.app.ui.settings

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.AppContainer
import com.kinetism.app.AppSession
import com.kinetism.app.BuildConfig
import com.kinetism.app.push.Push
import com.kinetism.app.reminders.Notifications
import com.kinetism.app.reminders.ReminderScheduler
import com.kinetism.app.settings.EdgeLine
import com.kinetism.app.settings.Settings
import com.kinetism.app.ui.auth.DISCLAIMER
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.common.SyncPill
import com.kinetism.app.ui.session.EngineeringSettingsCard
import com.kinetism.app.ui.session.SensorStatusCard
import com.kinetism.app.ui.session.StatusLevel
import com.kinetism.app.ui.session.sensorStatus
import com.kinetism.data.backend.AuthState
import com.kinetism.data.demo.DemoRole
import com.kinetism.data.model.PatientRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.domain.sensor.Source
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Appearance
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    session: AppSession,
    repository: KinetismRepository,
    patient: PatientRow?,
    onBack: (() -> Unit)?,
    onSignOut: () -> Unit,
    /** Patients only: the sensor card opens the connection screen. */
    onConnectSensor: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = Settings())
    val auth by session.authState.collectAsStateWithLifecycle()
    val sync by repository.syncState.collectAsStateWithLifecycle()
    val outbox by repository.outboxItems.collectAsStateWithLifecycle(initialValue = emptyList())
    val sensor by container.sensorHub.snapshot.collectAsStateWithLifecycle()
    var pickTime by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var port by remember(settings.udpPort) { mutableStateOf(settings.udpPort.toString()) }
    val signedIn = auth as? AuthState.SignedIn

    val notificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) pickTime = true
        }

    fun enableReminders() {
        if (Build.VERSION.SDK_INT >= 33 && !Notifications.canPost(context)) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            pickTime = true
        }
    }

    val name = signedIn?.profile?.fullName?.ifBlank { null } ?: patient?.fullName
    KScaffold(
        title = if (patient != null) "Me" else "Settings",
        subtitle = name,
        onBack = onBack,
        largeTitle = onBack == null,
    ) {
        if (onConnectSensor != null) {
            val status = sensorStatus(sensor.source, sensor.state, sensor.stats)
            SensorStatusCard(
                status,
                showHints = false,
                onClick = onConnectSensor,
                footer = {
                    if (sensor.source == Source.NONE || status.level == StatusLevel.ERROR) {
                        PrimaryButton("Connect sensor", onConnectSensor)
                    } else {
                        SecondaryButton("Sensor settings", onConnectSensor, Modifier.fillMaxWidth())
                    }
                },
            )
        }
        KCard {
            SectionHeader("Account")
            Spacer(Modifier.height(8.dp))
            KeyValue("Name", signedIn?.profile?.fullName?.ifBlank { null } ?: patient?.fullName ?: "—")
            KeyValue("Email", signedIn?.email ?: "—")
            KeyValue("Role", if (signedIn?.isPhysio == true) "Physiotherapist" else "Patient")
            if (patient != null) KeyValue("Patient ID", patient.patientCode)
            if (session.isDemo) KeyValue("Mode", "Demo (synthetic data)", valueColor = Kin.Warn)
        }

        val look by container.appearance.prefsFlow.collectAsStateWithLifecycle()
        KCard {
            SectionHeader("Appearance", eyebrow = "Black or White")
            Spacer(Modifier.height(4.dp))
            Column(Modifier.selectableGroup()) {
                for (option in Appearance.entries) {
                    ChoiceRow(option.label, appearanceHint(option), look.appearance == option) { container.appearance.setAppearance(option) }
                }
            }
            Text(
                "Exercise games always stay black, so the 3D arm is easy to see from a distance.",
                style = MaterialTheme.typography.bodySmall,
                color = Kin.Muted,
            )
        }

        if (patient != null) {
            KCard {
                SectionHeader("Edge line", eyebrow = "For one-sided neglect")
                Spacer(Modifier.height(8.dp))
                Text(
                    "A coloured line along one edge of every screen shows where to start looking. Ask your physiotherapist which side helps.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Kin.Muted,
                )
                Column(Modifier.selectableGroup()) {
                    for (option in EdgeLine.entries) {
                        ChoiceRow(option.label, null, look.edgeLine == option) { container.appearance.setEdgeLine(option) }
                    }
                }
            }
        }

        KCard {
            SectionHeader("Sync") { if (!session.isDemo) SyncPill(sync, outbox.size) { scope.launch { repository.refresh() } } }
            Spacer(Modifier.height(8.dp))
            Text(syncText(session.isDemo, outbox.size), style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            if (container.engineeringRecording.available) {
                Spacer(Modifier.height(8.dp))
                Text(ENGINEERING_SYNC_TEXT, style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            }
            val parked = outbox.filter { it.failed }
            if (parked.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Banner("${parked.size} upload(s) were refused: ${parked.first().lastError ?: "unknown reason"}", tone = Tone.ERROR)
                QuietButton("Retry refused uploads", { scope.launch { repository.retryFailedUploads() } })
            }
            if (!session.isDemo) QuietButton("Sync now", { scope.launch { repository.refresh() } })
        }

        if (patient != null) {
            KCard {
                SectionHeader("Daily reminder")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (settings.reminderEnabled) "Every day at ${hhmm(settings.reminderHour, settings.reminderMinute)}" else "Off",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text("A notification on this phone, even without internet.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                    }
                    Switch(
                        checked = settings.reminderEnabled,
                        onCheckedChange = { on ->
                            if (on) {
                                enableReminders()
                            } else {
                                scope.launch {
                                    container.settings.setReminder(false, settings.reminderHour, settings.reminderMinute)
                                    ReminderScheduler.cancel(context)
                                }
                            }
                        },
                        modifier = Modifier.semantics { contentDescription = "Daily reminder" },
                    )
                }
                if (settings.reminderEnabled) QuietButton("Change time", { pickTime = true })
                if (!Push.configured) {
                    Text("Messages from your physiotherapist appear in Notifications inside the app.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                }
            }
        }

        KCard {
            SectionHeader("Sessions")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Voice encouragement", style = MaterialTheme.typography.bodyLarge)
                    Text("Spoken prompts during games.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                }
                Switch(
                    checked = settings.voiceEnabled,
                    onCheckedChange = { scope.launch { container.settings.setVoice(it) } },
                    modifier = Modifier.semantics { contentDescription = "Voice encouragement" },
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                port,
                { text -> port = text.filter(Char::isDigit).take(5) },
                label = { Text("Wi-Fi sensor UDP port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            val parsed = port.toIntOrNull()
            if (parsed != null && parsed != settings.udpPort && parsed in 1024..65535) {
                QuietButton("Save port", { scope.launch { container.settings.setUdpPort(parsed) } })
            }
        }

        if (session.isDemo && patient != null && container.engineeringRecording.available) {
            EngineeringSettingsCard(container.engineeringRecording)
        }

        KCard {
            SectionHeader("About")
            Spacer(Modifier.height(8.dp))
            KeyValue("Version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            KeyValue("Server", if (session.isDemo) "Demo (none)" else container.backendConfig.url.removePrefix("https://").removePrefix("http://"))
            KeyValue("Push notifications", if (Push.configured) "On" else "Not configured in this build")
            Spacer(Modifier.height(8.dp))
            Text(DISCLAIMER, style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
        }

        if (session.isDemo) {
            val role = if (patient == null) DemoRole.PATIENT else DemoRole.PHYSIO
            PrimaryButton(
                if (patient == null) "Switch to patient demo" else "Switch to physiotherapist demo",
                { container.startDemo(role) },
            )
            SecondaryButton("Exit demo", { container.exitDemo() }, Modifier.fillMaxWidth())
            if (BuildConfig.DEBUG && patient == null) {
                var restored by remember { mutableStateOf<String?>(null) }
                QuietButton("Restore sample recordings", {
                    val added = container.restoreSamples()
                    restored = if (added == 0) "All sample recordings are already here." else "Restored $added sample recordings."
                }, Modifier.fillMaxWidth())
                restored?.let { Banner(it, tone = Tone.GOOD) }
            }
        } else {
            SecondaryButton("Sign out", { if (outbox.isEmpty()) onSignOut() else confirmSignOut = true }, Modifier.fillMaxWidth())
        }
        Spacer(Modifier.padding(bottom = 24.dp))
    }

    if (pickTime) {
        val state = rememberTimePickerState(settings.reminderHour, settings.reminderMinute, is24Hour = false)
        AlertDialog(
            onDismissRequest = { pickTime = false },
            title = { Text("Reminder time") },
            text = { TimePicker(state) },
            confirmButton = {
                TextButton(onClick = {
                    pickTime = false
                    scope.launch {
                        container.settings.setReminder(true, state.hour, state.minute)
                        ReminderScheduler.schedule(context, state.hour, state.minute)
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { pickTime = false }) { Text("Cancel") } },
        )
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Uploads still waiting") },
            text = { Text("${outbox.size} result(s) have not reached the server yet. They stay on this phone and upload the next time you sign in.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmSignOut = false
                    onSignOut()
                }) { Text("Sign out anyway") }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Stay signed in") } },
        )
    }
}

/** Game rounds and arm checks only: nothing else is ever queued. */
internal fun syncText(
    isDemo: Boolean,
    pending: Int,
): String = when {
    isDemo -> "Demo mode: results stay in this temporary demo. Nothing is sent or synced to an account."
    pending == 0 -> "No game or arm-check results are waiting to upload."
    else -> "$pending game or arm-check result(s) saved on this phone, waiting to upload."
}

internal const val ENGINEERING_SYNC_TEXT = "Engineering recordings are never synced. Their files stay on this phone."

fun hhmm(
    hour: Int,
    minute: Int,
): String {
    val h12 = if (hour % 12 == 0) 12 else hour % 12
    return String.format(Locale.ROOT, "%d:%02d %s", h12, minute, if (hour < 12) "am" else "pm")
}

private fun appearanceHint(option: Appearance): String = when (option) {
    Appearance.SYSTEM -> "Follows the phone's dark or light setting"
    Appearance.BLACK -> "Light text on black, always"
    Appearance.WHITE -> "Dark text on white, always"
}

/** One choice of a radio group: the whole 56 dp row is the target. */
@Composable
private fun ChoiceRow(
    label: String,
    hint: String?,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = Kin.Accent, unselectedColor = Kin.Muted))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
        }
    }
}

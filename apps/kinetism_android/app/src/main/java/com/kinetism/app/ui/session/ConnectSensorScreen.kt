package com.kinetism.app.ui.session

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.ui.PatientDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.domain.sensor.Source
import com.kinetism.sensor.SensorPermissions
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import com.kinetism.ui.theme.KinType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.kinetism.app.settings.Settings as AppSettings

/** Settings key remembered for each source ([Source.fromKey] reads it back). */
fun Source.settingsKey(): String = when (this) {
    Source.BLUETOOTH -> "bluetooth"
    Source.WIFI -> "wifi"
    Source.SIMULATOR -> "simulator"
    Source.NONE -> ""
}

/**
 * Choose and connect the sensor: the Bluetooth `Physio_A` pair, a Wi-Fi `KIN1` board or the
 * simulator, with live link status, troubleshooting and a strap guide. Calls [onConnected]
 * once a source chosen here is live.
 */
@Composable
fun ConnectSensorScreen(
    deps: PatientDeps,
    onBack: () -> Unit,
    onConnected: () -> Unit,
) {
    val container = deps.container
    val hub = container.sensorHub
    val arm = rememberLiveArm(deps)
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val snapshot by hub.snapshot.collectAsStateWithLifecycle()
    val armState by arm.state.collectAsStateWithLifecycle()
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    var ips by remember { mutableStateOf(hub.localIpv4()) }
    var requested by rememberSaveable { mutableStateOf<Source?>(null) }
    var hasPermission by remember { mutableStateOf(SensorPermissions.hasBluetooth(context)) }
    var denied by rememberSaveable { mutableStateOf(false) }
    var deniedForGood by rememberSaveable { mutableStateOf(false) }
    var left by remember { mutableStateOf(false) }
    // Non-null only while a debug demo has engineering recording switched on.
    val recorder by container.engineeringRecording.controller.collectAsStateWithLifecycle()
    val engineering = recorder?.takeIf { deps.isDemo }

    // Leaves once: the automatic continue and the Done button must not both pop the screen.
    fun leave() {
        if (!left) {
            left = true
            requested = null
            onConnected()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasPermission = SensorPermissions.hasBluetooth(context)
        if (hasPermission) {
            denied = false
            deniedForGood = false
        }
        ips = hub.localIpv4()
    }

    fun connect(source: Source) {
        requested = source
        arm.connect(source, settings.udpPort)
        if (source == Source.WIFI) ips = hub.localIpv4()
        scope.launch { container.settings.setPreferredSource(source.settingsKey()) }
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            hasPermission = SensorPermissions.hasBluetooth(context)
            if (hasPermission) {
                denied = false
                deniedForGood = false
                connect(Source.BLUETOOTH)
            } else if (result.isNotEmpty()) {
                denied = true
                // No rationale after a refusal means "don't ask again": only the app settings can grant it now.
                deniedForGood =
                    activity != null &&
                    SensorPermissions.bluetooth().any { !ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
            }
        }

    val status = sensorStatus(snapshot.source, snapshot.state, snapshot.stats, ips, settings.udpPort)
    val preferred = Source.fromKey(settings.preferredSource)
    val active = snapshot.source
    // Continue on its own only once the chosen sensor sends readings and nothing needs checking.
    val ready =
        requested != null &&
            // Engineering recording works from this screen, so it stays.
            engineering == null &&
            requested == active &&
            snapshot.stats.packets > 0 &&
            (status.level == StatusLevel.LIVE || status.level == StatusLevel.SIMULATED)

    LaunchedEffect(ready) {
        if (ready) {
            delay(CONNECTED_PAUSE_MS)
            leave()
        }
    }

    KScaffold(title = "Connect sensor", onBack = onBack) {
        SensorStatusCard(
            status,
            footer =
            if (active != Source.NONE) {
                {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (snapshot.state.isLive()) PrimaryButton("Done", { leave() })
                        SecondaryButton(
                            if (active == Source.SIMULATOR) "Stop simulator" else "Disconnect",
                            {
                                requested = null
                                arm.disconnect()
                            },
                            Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                null
            },
        )
        if (active == Source.SIMULATOR) {
            Banner(
                if (deps.isDemo) {
                    "SIMULATOR: not real sensors. In the demo its attempts are saved to the demo only."
                } else {
                    "SIMULATOR: not real sensors, results are practice only and never saved."
                },
                tone = Tone.WARN,
            )
        }

        if (engineering != null) {
            RecordingPanel(container.engineeringRecording, engineering, hub)
            if (active == Source.SIMULATOR) SimulatorControls(arm, armState.sim)
        }

        SectionHeader("Choose the sensor")
        SourceCard(
            title = "Bluetooth · Physio_A pair",
            body = "Two sensors: upper arm and forearm. Measures shoulder abduction and elbow flexion, and plays every game.",
            active = active == Source.BLUETOOTH,
            lastUsed = preferred == Source.BLUETOOTH,
        ) {
            Text(bluetoothRationale(), style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
            if (denied && !hasPermission) {
                if (deniedForGood) {
                    Banner("Bluetooth access is turned off for Kinetism. Allow Nearby devices in the app settings to use the Physio_A sensor.", tone = Tone.WARN)
                    QuietButton("Open app settings", { openSettings(context, appDetails = true) })
                } else {
                    Banner("Without this permission Kinetism cannot find the sensor. You can allow it on the next try.", tone = Tone.WARN)
                }
            }
            if (active == Source.BLUETOOTH && status.hints.any { "bluetooth is off" in it.lowercase() }) {
                QuietButton("Open Bluetooth settings", { openSettings(context, appDetails = false) })
            }
            PrimaryButton(
                if (active == Source.BLUETOOTH) "Reconnect Bluetooth" else "Connect Bluetooth",
                {
                    if (SensorPermissions.hasBluetooth(context)) {
                        connect(Source.BLUETOOTH)
                    } else {
                        permissionLauncher.launch(SensorPermissions.bluetooth())
                    }
                },
            )
        }
        SourceCard(
            title = "Wi-Fi · KIN1 sensor",
            body = "One sensor on the upper arm. Shoulder abduction and the games work; elbow flexion needs the Bluetooth pair.",
            active = active == Source.WIFI,
            lastUsed = preferred == Source.WIFI,
        ) {
            Text("This phone's address", style = MaterialTheme.typography.labelMedium, color = Kin.Muted)
            Text(
                if (ips.isEmpty()) "No network address yet" else ips.joinToString("\n"),
                style = KinType.mono.copy(fontSize = 20.sp, lineHeight = 26.sp),
            )
            Text(udpHostHint(ips, settings.udpPort), style = MaterialTheme.typography.bodyMedium)
            Text(
                "The phone and the sensor must be on the same Wi-Fi network. The port can be changed in Settings.",
                style = MaterialTheme.typography.bodySmall,
                color = Kin.Muted,
            )
            QuietButton("Refresh address", { ips = hub.localIpv4() })
            PrimaryButton(if (active == Source.WIFI) "Listen again" else "Listen for the Wi-Fi sensor", { connect(Source.WIFI) })
        }
        SourceCard(
            title = "Simulator",
            body =
            if (deps.isDemo) {
                "A virtual arm sends real sensor packets. Demo: its attempts are saved to the demo only."
            } else {
                "Practice — never saved. A virtual arm sends real sensor packets through the same steps as a sensor, to try calibration and measuring without hardware."
            },
            active = active == Source.SIMULATOR,
            lastUsed = preferred == Source.SIMULATOR,
        ) {
            SecondaryButton(
                if (active == Source.SIMULATOR) "Restart simulator" else "Start simulator",
                { connect(Source.SIMULATOR) },
                Modifier.fillMaxWidth(),
            )
        }

        SectionHeader("Strap guide")
        KCard {
            StrapGuide(wifi = active == Source.WIFI || (active == Source.NONE && preferred == Source.WIFI), side = armState.side)
        }
        Spacer(Modifier.height(12.dp))
    }
}

private const val CONNECTED_PAUSE_MS = 700L

@Composable
private fun SourceCard(
    title: String,
    body: String,
    active: Boolean,
    lastUsed: Boolean,
    content: @Composable () -> Unit,
) {
    KCard(highlight = active) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (active || lastUsed) {
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (active) Pill("Selected", tone = Tone.GOOD) else Pill("Last used", tone = Tone.INFO)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

private fun bluetoothRationale(): String = if (Build.VERSION.SDK_INT >= 31) {
    "Kinetism asks for the Nearby devices permission to find and connect to the Physio_A sensor. It is not used to find your location."
} else {
    "On this Android version, finding Bluetooth sensors needs the Location permission. Kinetism does not use your location."
}

/** The app's own settings page (to allow a refused permission) or the Bluetooth settings. */
private fun openSettings(
    context: Context,
    appDetails: Boolean,
) {
    val intent =
        if (appDetails) {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        } else {
            Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        }
    try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // No settings screen on this device: the banner text still says what to do.
    }
}

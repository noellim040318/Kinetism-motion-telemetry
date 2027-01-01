package com.kinetism.sensor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.FrameResult
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.SensorLink
import com.kinetism.domain.sensor.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.ktx.suspend
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** GATT client for the `Physio_A` master (Nordic BLE library handles the operation queue). */
internal class PhysioBleManager(
    context: Context,
) : BleManager(context) {
    var onData: ((ByteArray) -> Unit)? = null

    /** The link's services are gone, which includes every disconnection. */
    var onLost: (() -> Unit)? = null
    private var telemetry: BluetoothGattCharacteristic? = null

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        val characteristic = gatt.getService(BleSource.SERVICE_UUID)?.getCharacteristic(BleSource.TELEMETRY_UUID) ?: return false
        if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0) return false
        telemetry = characteristic
        return true
    }

    override fun initialize() {
        // The CSV payload is ~55 bytes; the default 23-byte ATT MTU would truncate it.
        // The connection interval is left to the firmware's 30-50 ms preference: a tight
        // interval starves the master's ESP-NOW reception of the forearm sensor.
        requestMtu(247).enqueue()
        setNotificationCallback(telemetry).with { _, data -> data.value?.let { onData?.invoke(it) } }
        enableNotifications(telemetry).enqueue()
    }

    override fun onServicesInvalidated() {
        telemetry = null
        onLost?.invoke()
    }
}

/**
 * Bluetooth source (desktop `sensor/ble.rs`): scan for `Physio_A`, connect, stream
 * notifications into the [SensorLink], report silence and reconnect a few times.
 */
internal class BleSource(
    private val context: Context,
    private val link: SensorLink,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::nanoTime,
) {
    /** Guards [current] and what a run owns or publishes. Never held across a suspension or a GATT call. */
    private val lock = Any()

    @Volatile private var current: Run? = null

    @Volatile private var lastDataNanos = 0L

    /** One GATT connection attempt of a run. Tests replace it. */
    internal var connect: suspend (Run, BleLinks) -> SessionEnd = { run, links -> session(run, links) }

    /**
     * One [start]. Its coroutine is only cancelled, not waited for, by the next one, so it may
     * still be running: everything it does to shared state goes through here and is refused
     * once it has been replaced.
     */
    internal inner class Run {
        var job: Job? = null

        /** Frees this run's GATT client; the argument says whether to disconnect first. */
        private var release: ((Boolean) -> Unit)? = null

        val isCurrent: Boolean get() = current === this

        fun publish(state: LinkState): Unit = synchronized(lock) {
            if (isCurrent) link.setState(Source.BLUETOOTH, state)
        }

        /** Takes charge of a GATT client. False, and nothing taken, when this run has been replaced. */
        fun own(release: (Boolean) -> Unit): Boolean = synchronized(lock) {
            isCurrent.also { if (it) this.release = release }
        }

        /** Frees this run's own client, never another run's. */
        fun release(disconnect: Boolean) {
            val owned = synchronized(lock) { release.also { release = null } }
            owned?.invoke(disconnect)
        }

        fun deliver(
            bytes: ByteArray,
            name: String,
            links: BleLinks,
            linkId: Long,
        ) {
            if (isCurrent) receive(bytes, name, links, linkId) { isCurrent }
        }
    }

    internal sealed interface SessionEnd {
        data class Dropped(
            val reason: String,
        ) : SessionEnd

        data class Failed(
            val message: String,
        ) : SessionEnd
    }

    fun start(links: BleLinks) {
        stop()
        val next = Run()
        synchronized(lock) { current = next }
        next.job = scope.launch { run(next, links) }
    }

    fun stop() {
        val old = synchronized(lock) { current.also { current = null } } ?: return
        old.job?.cancel()
        old.release(disconnect = true)
    }

    private suspend fun run(
        run: Run,
        links: BleLinks,
    ) {
        var attempts = 0
        while (run.isCurrent) {
            val started = clock()
            val end =
                try {
                    connect(run, links)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    SessionEnd.Failed("Bluetooth permission is needed to connect the sensor.")
                } catch (e: Exception) {
                    SessionEnd.Failed(e.message ?: "Bluetooth error")
                }
            // Replaced while the attempt ran: its outcome is of no interest to anyone.
            if (!run.isCurrent) return
            if (clock() - started > 10_000_000_000L) attempts = 0
            when (end) {
                is SessionEnd.Dropped ->
                    if (attempts < MAX_RECONNECTS) {
                        attempts++
                        run.publish(LinkState.Reconnecting("${end.reason} - retry $attempts/$MAX_RECONNECTS"))
                        run.release(disconnect = false)
                        delay(1500)
                    } else {
                        run.publish(LinkState.Error(end.reason))
                        run.release(disconnect = false)
                        return
                    }
                is SessionEnd.Failed -> {
                    run.publish(LinkState.Error(end.message))
                    run.release(disconnect = false)
                    return
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun session(
        run: Run,
        links: BleLinks,
    ): SessionEnd {
        if (!SensorPermissions.hasBluetooth(context)) return SessionEnd.Failed("Allow Kinetism to find nearby devices, then connect again.")
        val bluetooth = context.getSystemService(BluetoothManager::class.java) ?: return SessionEnd.Failed("This phone has no Bluetooth.")
        val adapter = bluetooth.adapter ?: return SessionEnd.Failed("This phone has no Bluetooth.")
        if (!adapter.isEnabled) return SessionEnd.Failed("Bluetooth is off. Turn it on and connect again.")
        run.publish(LinkState.Scanning)
        val device =
            alreadyConnected(bluetooth)
                ?: scan(adapter)
                ?: return SessionEnd.Failed("$DEVICE_NAME not found. Switch the sensor on and close any other app connected to it (a connected sensor stops advertising).")
        val name = device.name?.takeIf { it.isNotBlank() } ?: DEVICE_NAME
        run.publish(LinkState.Connecting(name))
        val m = PhysioBleManager(context)
        val release = { disconnect: Boolean ->
            // A late callback of a released link must not reach the next one's state.
            m.onData = null
            m.onLost = null
            if (disconnect) quietly { m.disconnect().enqueue() }
            quietly { m.close() }
        }
        if (!run.own(release)) return SessionEnd.Dropped("Stopped")
        lastDataNanos = clock()
        // Each registration keeps its own link's id; 0 until that link is up.
        val linkId = AtomicLong()
        m.onData = { bytes -> run.deliver(bytes, name, links, linkId.get()) }
        m.onLost = { links.lost(linkId.get()) }
        try {
            return stream(run, m, device, name, links, linkId)
        } finally {
            links.lost(linkId.get())
            // Stopped between taking the client and connecting it: stop() may have run too early to disconnect.
            if (!run.isCurrent) release(true)
        }
    }

    private suspend fun stream(
        run: Run,
        m: PhysioBleManager,
        device: BluetoothDevice,
        name: String,
        links: BleLinks,
        linkId: AtomicLong,
    ): SessionEnd {
        try {
            m
                .connect(device)
                .useAutoConnect(false)
                .retry(2, 300)
                .timeout(CONNECT_TIMEOUT_MS)
                .suspend()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return SessionEnd.Dropped("Could not connect to $name")
        }
        linkId.set(links.connected())
        run.publish(LinkState.Streaming(name))
        return watch(run, m, name)
    }

    private suspend fun watch(
        run: Run,
        m: PhysioBleManager,
        name: String,
    ): SessionEnd {
        var silent = false
        while (run.isCurrent) {
            delay(500)
            if (!m.isConnected) return SessionEnd.Dropped("Sensor disconnected")
            val quiet = clock() - lastDataNanos > SILENCE_NANOS
            if (quiet && !silent) {
                silent = true
                run.publish(LinkState.NoData(name))
            } else if (!quiet && silent) {
                silent = false
            }
        }
        return SessionEnd.Dropped("Stopped")
    }

    /** One notification of the link [linkId]: the recording tap first, with the bytes untouched, then the tracker. */
    internal fun receive(
        bytes: ByteArray,
        name: String,
        links: BleLinks,
        linkId: Long,
        stillCurrent: () -> Boolean = { true },
    ) {
        val live = links.notification(linkId, bytes)
        onNotification(bytes, name, live, stillCurrent)
    }

    private fun onNotification(
        bytes: ByteArray,
        name: String,
        live: Boolean,
        stillCurrent: () -> Boolean,
    ) {
        val resumed = clock() - lastDataNanos > SILENCE_NANOS
        lastDataNanos = clock()
        link.atomically {
            val result = FrameParser.parse(bytes)
            // Under the link's lock, after which a replaced run can no longer refresh the ages.
            if (live && stillCurrent()) noteNotification(Source.BLUETOOTH, paired = result is FrameResult.Ok && result.frame.isPaired)
            when (result) {
                is FrameResult.Ok -> push(Source.BLUETOOTH, result.frame)
                is FrameResult.Err -> invalid(Source.BLUETOOTH, result.error.message)
            }
            if (resumed || state() !is LinkState.Streaming) setState(Source.BLUETOOTH, LinkState.Streaming(name))
        }
    }

    /** A sensor already connected to this phone (e.g. by a previous session) does not advertise. */
    @SuppressLint("MissingPermission")
    private fun alreadyConnected(bluetooth: BluetoothManager): BluetoothDevice? = runCatching {
        bluetooth.getConnectedDevices(BluetoothProfile.GATT).firstOrNull { it.name?.startsWith(DEVICE_NAME) == true }
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private suspend fun scan(adapter: BluetoothAdapter): BluetoothDevice? = withTimeoutOrNull(SCAN_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val scanner = adapter.bluetoothLeScanner
            if (scanner == null) {
                cont.resumeWithException(IllegalStateException("Bluetooth is off. Turn it on and connect again."))
                return@suspendCancellableCoroutine
            }
            val target = ParcelUuid(SERVICE_UUID)
            val callback =
                object : ScanCallback() {
                    override fun onScanResult(
                        callbackType: Int,
                        result: ScanResult,
                    ) {
                        val name = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull()
                        val matches = name?.startsWith(DEVICE_NAME) == true || result.scanRecord?.serviceUuids?.contains(target) == true
                        if (matches && cont.isActive) {
                            quietly { scanner.stopScan(this) }
                            cont.resume(result.device)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Bluetooth scan failed (code $errorCode). Try again."))
                    }
                }
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(null, settings, callback)
            cont.invokeOnCancellation { quietly { scanner.stopScan(callback) } }
        }
    }

    companion object {
        const val DEVICE_NAME = "Physio_A"
        val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        val TELEMETRY_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        const val SCAN_TIMEOUT_MS = 12_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val SILENCE_NANOS = 3_000_000_000L
        const val MAX_RECONNECTS = 5
    }
}

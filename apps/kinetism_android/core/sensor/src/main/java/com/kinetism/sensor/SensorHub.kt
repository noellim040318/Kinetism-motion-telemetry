package com.kinetism.sensor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.kinetism.domain.math.Quat
import com.kinetism.domain.sensor.FrameParser
import com.kinetism.domain.sensor.LinkState
import com.kinetism.domain.sensor.LinkStats
import com.kinetism.domain.sensor.SensorLink
import com.kinetism.domain.sensor.Source
import com.kinetism.domain.sensor.TimedFrame
import com.kinetism.domain.sensor.Udp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

/** What the UI shows about the sensor link. */
data class SensorSnapshot(
    val source: Source = Source.NONE,
    val state: LinkState = LinkState.Idle,
    val stats: LinkStats = LinkStats(),
)

/**
 * Sees the raw notifications of the active source, beside the tracker's queue and never
 * instead of it. Called on the threads that change the source and deliver data; it must not
 * block or do I/O. An [Exception] it throws is counted in [SensorHub.tapDiagnostics] and kept
 * away from the tracker; an [Error] is not caught.
 */
fun interface RawSensorTap {
    /**
     * A new connection of [source] ([Source.NONE]: none). Bluetooth is announced once for every
     * physical GATT link, after it is up; until then it is [Source.NONE].
     */
    fun connected(source: Source): RawSensorConnection
}

/** Takes the raw data of one connection, and only of that one. */
fun interface RawSensorConnection {
    /** One notification exactly as received. [bytes] may be reused after this returns. */
    fun notification(bytes: ByteArray)

    /**
     * The user is switching to another source, [next] ([Source.NONE]: disconnecting). Called
     * before the new source is announced, which for Bluetooth is only once its link is up.
     */
    fun replaced(next: Source) {}

    /** The physical link dropped by itself. A source change announces a new connection instead. */
    fun lost() {}

    /** The tap threw for this connection, so what it took may be incomplete. */
    fun failed() {}
}

/** Exceptions thrown by the raw tap since the app started. Class names only: no data, no identity. */
data class RawTapDiagnostics(
    val connectFailures: Long = 0,
    val notificationFailures: Long = 0,
    val lostFailures: Long = 0,
    val lastFailure: String? = null,
)

/** What one run of [BleSource] reports about its GATT links. Never throws an [Exception]. */
internal interface BleLinks {
    /** A link is up. Returns its id, or 0 when this run of the source has been replaced. */
    fun connected(): Long

    /** False when [link] is not the link that is up now. */
    fun notification(
        link: Long,
        bytes: ByteArray,
    ): Boolean

    fun lost(link: Long)
}

/**
 * The phone's sensor connection (desktop `SensorHub`): one active source at a time —
 * the `Physio_A` Bluetooth pair, a Wi-Fi `KIN1` board, or the simulator. Frames from
 * every source go through the same [SensorLink] queue and parsers.
 */
class SensorHub(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    val link = SensorLink()
    internal val ble = BleSource(context, link, scope)
    private val udp = UdpSource(context, link, scope)
    private val state = MutableStateFlow(SensorSnapshot())
    val snapshot: StateFlow<SensorSnapshot> = state.asStateFlow()
    private var ticker: Job? = null

    /** The tap's connection and the Bluetooth link it belongs to (0 for every other source). */
    private class Feed(
        val link: Long,
        val connection: RawSensorConnection,
    )

    /** Guards the fields below. Delivering data takes no lock: it reads [feed] once. */
    private val tapLock = Any()
    private var tap: RawSensorTap? = null

    @Volatile private var feed: Feed? = null

    /** Changes at every source change, so a Bluetooth run that is ending cannot report a link. */
    private var bleRun = 0L

    /** The GATT link that is up, or 0. */
    @Volatile private var bleLink = 0L
    private var lastLink = 0L

    private val diagnostics = MutableStateFlow(RawTapDiagnostics())
    val tapDiagnostics: StateFlow<RawTapDiagnostics> = diagnostics.asStateFlow()

    private fun stopAll(
        next: Source,
        nextState: LinkState,
    ) {
        // The tap first: stopping the old link must not look like a dropped one.
        synchronized(tapLock) {
            bleRun++
            bleLink = 0
            // A restart of the same source is not a switch.
            if (next != link.source()) replace(next)
            announce(if (next == Source.BLUETOOTH) Source.NONE else next)
        }
        ble.stop()
        udp.stop()
        link.reset(next, nextState)
        publish()
    }

    fun connectBluetooth() {
        stopAll(Source.BLUETOOTH, LinkState.Scanning)
        ble.start(bleLinks())
        SensorService.start(context)
        tick()
    }

    fun connectWifi(port: Int = Udp.DEFAULT_PORT) {
        stopAll(Source.WIFI, LinkState.Listening("UDP $port"))
        udp.start(port)
        SensorService.start(context)
        tick()
    }

    fun startSimulator() {
        stopAll(Source.SIMULATOR, LinkState.Simulated)
        SensorService.stop(context)
        tick()
    }

    fun disconnect() {
        stopAll(Source.NONE, LinkState.Idle)
        SensorService.stop(context)
        ticker?.cancel()
        ticker = null
    }

    /** Frames received since the previous call (the tracker's input). */
    fun drain(): List<TimedFrame> = link.drain()

    /** Sets or removes the raw tap. A tap set now is told about the current connection at once. */
    fun setRawTap(newTap: RawSensorTap?) = synchronized(tapLock) {
        tap = newTap
        feed = null
        val source = link.source()
        if (source == Source.BLUETOOTH) {
            announce(if (bleLink != 0L) source else Source.NONE, bleLink)
        } else {
            announce(source)
        }
    }

    /** Call with [tapLock] held. */
    private fun replace(next: Source) {
        val connection = feed?.connection ?: return
        try {
            connection.replaced(next)
        } catch (e: Exception) {
            tapFailed(connection, e) { it.copy(connectFailures = it.connectFailures + 1) }
        }
    }

    /** Call with [tapLock] held. */
    private fun announce(
        source: Source,
        linkId: Long = 0,
    ) {
        val previous = feed?.connection
        feed = null
        val current = tap ?: return
        try {
            feed = Feed(linkId, current.connected(source))
        } catch (e: Exception) {
            // The previous connection may not know it was replaced.
            tapFailed(previous, e) { it.copy(connectFailures = it.connectFailures + 1) }
        }
    }

    /** The reports of the Bluetooth run that starts now. */
    internal fun bleLinks(): BleLinks {
        val run = synchronized(tapLock) { bleRun }
        return object : BleLinks {
            override fun connected(): Long = synchronized(tapLock) {
                if (run != bleRun) return 0
                bleLink = ++lastLink
                this@SensorHub.link.clearNotificationAges()
                announce(Source.BLUETOOTH, bleLink)
                bleLink
            }

            override fun notification(
                link: Long,
                bytes: ByteArray,
            ): Boolean {
                if (link == 0L || link != bleLink) return false
                val target = feed
                if (target != null && target.link == link) forward(target.connection, bytes)
                return true
            }

            override fun lost(link: Long): Unit = synchronized(tapLock) {
                if (link == 0L || link != bleLink) return
                bleLink = 0
                this@SensorHub.link.clearNotificationAges()
                val target = feed ?: return
                feed = null
                try {
                    target.connection.lost()
                } catch (e: Exception) {
                    tapFailed(target.connection, e) { it.copy(lostFailures = it.lostFailures + 1) }
                }
            }
        }
    }

    private fun forward(
        connection: RawSensorConnection,
        bytes: ByteArray,
    ) {
        try {
            connection.notification(bytes)
        } catch (e: Exception) {
            tapFailed(connection, e) { it.copy(notificationFailures = it.notificationFailures + 1) }
        }
    }

    private fun tapFailed(
        connection: RawSensorConnection?,
        cause: Exception,
        count: (RawTapDiagnostics) -> RawTapDiagnostics,
    ) {
        val name = cause.javaClass.simpleName
        // Once: a tap that fails on every notification must not flood the log.
        if (diagnostics.value.lastFailure == null) Log.w("SensorHub", "raw sensor tap failed: $name")
        diagnostics.update { count(it).copy(lastFailure = name) }
        try {
            connection?.failed()
        } catch (e: Exception) {
            diagnostics.update { it.copy(lastFailure = e.javaClass.simpleName) }
        }
    }

    /** A simulated reading, through the same text parser as Bluetooth data. */
    fun pushSimulated(
        upper: Quat,
        forearm: Quat?,
    ) {
        val frame = FrameParser.encode(upper, forearm)
        link.pushSimulated(frame)
        val raw = feed ?: return
        // The link ignores a frame when the simulator is not the source; so does the tap.
        if (link.source() == Source.SIMULATOR) forward(raw.connection, frame.toByteArray(Charsets.UTF_8))
    }

    fun publish() {
        state.value = SensorSnapshot(link.source(), link.state(), link.stats())
    }

    private fun tick() {
        if (ticker?.isActive == true) return
        ticker =
            scope.launch {
                while (isActive) {
                    publish()
                    delay(250)
                }
            }
    }

    /** This phone's IPv4 addresses: the firmware's `UDP_HOST` must be one of them. */
    fun localIpv4(): List<String> = runCatching {
        NetworkInterface
            .getNetworkInterfaces()
            .toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())
}

object SensorPermissions {
    /** Runtime permissions needed to scan for and connect to the Bluetooth sensor. */
    fun bluetooth(): Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else {
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun hasBluetooth(context: Context): Boolean = bluetooth().all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
}

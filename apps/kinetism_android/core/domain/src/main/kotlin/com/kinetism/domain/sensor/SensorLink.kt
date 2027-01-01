package com.kinetism.domain.sensor

/*
 * Sensor link state (desktop `sensor/mod.rs` without the BLE, UDP and UI parts): which
 * input feeds the tracker (Bluetooth `Physio_A` pair, Wi-Fi `KIN1` UDP or the built-in
 * simulator), its connection state, statistics and the queue of received frames.
 */

/** Which input feeds the tracker. Only the active source may change the link state. */
enum class Source {
    NONE,
    BLUETOOTH,
    WIFI,
    SIMULATOR,
    ;

    companion object {
        val DEFAULT = NONE

        fun fromKey(key: String): Source? = when (key.trim().lowercase()) {
            "bluetooth", "ble" -> BLUETOOTH
            "wifi", "wi-fi", "udp" -> WIFI
            "sim", "simulator" -> SIMULATOR
            else -> null
        }
    }
}

sealed class LinkState {
    data object Idle : LinkState()

    data object Scanning : LinkState()

    data class Connecting(
        val name: String,
    ) : LinkState()

    data class Streaming(
        val name: String,
    ) : LinkState()

    /** Connected, but the sensor sends no readings. */
    data class NoData(
        val name: String,
    ) : LinkState()

    data class Reconnecting(
        val reason: String,
    ) : LinkState()

    /** Wi-Fi socket open, waiting for packets. */
    data class Listening(
        val label: String,
    ) : LinkState()

    data object Simulated : LinkState()

    data class Error(
        val message: String,
    ) : LinkState()

    /** Frames are arriving: repaint and measure. */
    fun isLive(): Boolean = this is Streaming || this == Simulated

    /** Show a spinner. */
    fun isBusy(): Boolean = this == Scanning || this is Connecting || this is Reconnecting || this is Listening

    /** Show "Connect sensor". */
    fun isIdle(): Boolean = this == Idle || this is Error
}

data class LinkStats(
    val packets: Long = 0,
    val invalidPackets: Long = 0,
    val rateHz: Float = 0f,
    val upperPresent: Boolean = false,
    val forearmPresent: Boolean = false,
    val lastInvalid: String? = null,
    /** Reported by the Wi-Fi sensor. */
    val batteryPercent: Int? = null,
    val accuracy: Int? = null,
    val deviceRateHz: Float? = null,
    /** Wi-Fi board (IP address) followed most recently; kept while waiting for it to return. */
    val wifiSender: String? = null,
)

/**
 * The state shared by the sensor tasks and the UI (desktop `sensor::Shared` behind its
 * mutex). Every method is thread-safe; [atomically] groups several calls into one update.
 * Arrival times come from [clock], a monotonic clock in nanoseconds.
 */
class SensorLink(
    private val clock: () -> Long = System::nanoTime,
) {
    private val lock = Any()
    private var source = Source.NONE
    private var state: LinkState = LinkState.Idle
    private val queue = ArrayDeque<TimedFrame>()
    private val arrivals = ArrayDeque<Long>()
    private var stats = LinkStats()
    private var lastFrameNanos: Long? = null
    private var lastNotificationNanos: Long? = null
    private var lastPairedNanos: Long? = null

    /** Runs [block] holding the link's lock, so a multi-step update is seen as one. */
    fun <R> atomically(block: SensorLink.() -> R): R = synchronized(lock) { block() }

    /** Switches to [source] in [state]; the queue and statistics restart. */
    fun reset(
        source: Source,
        state: LinkState,
    ) {
        synchronized(lock) {
            this.source = source
            this.state = state
            queue.clear()
            arrivals.clear()
            stats = LinkStats()
            lastFrameNanos = null
            clearNotificationAges()
        }
    }

    /** Time since the last frame of this source; null before its first one. */
    fun lastFrameAgeNanos(): Long? = synchronized(lock) { lastFrameNanos?.let { clock() - it } }

    /*
     * Runtime diagnostics only: nothing here is recorded or reaches the tracker. They are apart
     * from [push] because the caller decides which notifications belong to the live connection.
     */

    /** A notification of [from] arrived; [paired] when it decoded to a frame with both orientations. */
    fun noteNotification(
        from: Source,
        paired: Boolean,
    ) {
        synchronized(lock) {
            if (source != from) return
            val now = clock()
            lastNotificationNanos = now
            if (paired) lastPairedNanos = now
        }
    }

    /** Starts the two ages again, for a new physical link or a new recording. */
    fun clearNotificationAges() {
        synchronized(lock) {
            lastNotificationNanos = null
            lastPairedNanos = null
        }
    }

    /** Time since the last notification, malformed ones included; null before the first. */
    fun lastNotificationAgeNanos(): Long? = synchronized(lock) { lastNotificationNanos?.let { clock() - it } }

    /** Time since the last frame with both orientations; null before the first. */
    fun lastPairedAgeNanos(): Long? = synchronized(lock) { lastPairedNanos?.let { clock() - it } }

    fun source(): Source = synchronized(lock) { source }

    fun state(): LinkState = synchronized(lock) { state }

    fun stats(): LinkStats = synchronized(lock) { stats }

    /** Ignored unless [from] is the active source (a stopping task cannot overwrite it). */
    fun setState(
        from: Source,
        state: LinkState,
    ) {
        synchronized(lock) {
            if (source == from) this.state = state
        }
    }

    fun push(
        from: Source,
        frame: SensorFrame,
    ) {
        synchronized(lock) {
            if (source != from) return
            val now = clock()
            lastFrameNanos = now
            arrivals.addLast(now)
            while (arrivals.firstOrNull()?.let { now - it > RATE_WINDOW_NANOS } == true) {
                arrivals.removeFirst()
            }
            stats =
                stats.copy(
                    packets = stats.packets + 1,
                    upperPresent = frame.upper != null,
                    forearmPresent = frame.forearm != null,
                    rateHz = arrivals.size.toFloat() / 2.0f,
                )
            if (queue.size >= MAX_QUEUE) queue.removeFirst()
            queue.addLast(TimedFrame(frame, now))
        }
    }

    fun invalid(
        from: Source,
        reason: String,
    ) {
        synchronized(lock) {
            if (source == from) {
                stats = stats.copy(invalidPackets = stats.invalidPackets + 1, lastInvalid = reason)
            }
        }
    }

    /** Wi-Fi status fields; [skipped] counts a valid packet that was not forwarded. */
    fun noteWifi(
        packet: Kin1Packet,
        skipped: Boolean,
    ) {
        synchronized(lock) {
            if (source != Source.WIFI) return
            stats =
                stats.copy(
                    packets = if (skipped) stats.packets + 1 else stats.packets,
                    batteryPercent = packet.batteryPercent,
                    accuracy = packet.accuracy,
                    deviceRateHz = packet.sampleRateHz,
                )
        }
    }

    /** The Wi-Fi board (IP address) whose packets are being used. */
    fun followWifi(sender: String) {
        synchronized(lock) {
            if (source == Source.WIFI) stats = stats.copy(wifiSender = sender)
        }
    }

    /** Frames received since the previous call. */
    fun drain(): List<TimedFrame> = synchronized(lock) {
        val frames = queue.toList()
        queue.clear()
        frames
    }

    /** Injects a simulated packet through the same parser as Bluetooth data. */
    fun pushSimulated(payload: String) {
        synchronized(lock) {
            val result = FrameParser.parse(payload)
            noteNotification(Source.SIMULATOR, paired = result is FrameResult.Ok && result.frame.isPaired)
            when (result) {
                is FrameResult.Ok -> push(Source.SIMULATOR, result.frame)
                is FrameResult.Err -> invalid(Source.SIMULATOR, result.error.message)
            }
        }
    }

    internal fun queuedFrames(): Int = synchronized(lock) { queue.size }

    companion object {
        /** An undrained queue keeps only the newest frames. */
        const val MAX_QUEUE: Int = 256

        /** [LinkStats.rateHz] counts the arrivals of the last 2 s. */
        const val RATE_WINDOW_NANOS: Long = 2_000_000_000L
    }
}

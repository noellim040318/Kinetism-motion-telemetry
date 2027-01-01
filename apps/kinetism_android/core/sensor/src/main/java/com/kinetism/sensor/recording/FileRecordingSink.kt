package com.kinetism.sensor.recording

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** One open output file. Tests replace it to simulate write, flush and close failures. */
internal interface SinkFile : Closeable {
    fun write(bytes: ByteArray)

    /** Forces written data to storage. */
    fun sync()
}

internal fun interface SinkFiles {
    fun append(file: File): SinkFile

    companion object {
        val DEFAULT = SinkFiles { file ->
            val stream = FileOutputStream(file, true)
            object : SinkFile {
                override fun write(bytes: ByteArray) = stream.write(bytes)

                override fun sync() = stream.fd.sync()

                override fun close() = stream.close()
            }
        }
    }
}

/**
 * Writes one recording to `<root>/recordings/<owner>/<recording id>/`; use a new instance per
 * recording. `<owner>` is a hash of the account reference, so no name, e-mail or token appears
 * in a path. The format is in `RecordingFileFormat.kt`. Files are private to the app but not
 * encrypted.
 *
 * **Buffering.** Rows collect in memory and are appended when [FLUSH_BYTES] are pending, when
 * [FLUSH_NANOS] of receive time passed since the last append, or on an event. A file is open
 * only during an append, so no descriptor outlives a call, even when a start or a stop is
 * abandoned. If the process dies, at most the rows since the last append are lost. Data is
 * forced to storage (`fsync`) at finalization only.
 *
 * **Incomplete marker.** `.incomplete` is created first and removed last, only when the
 * recording ended COMPLETED and every file was written, synced, closed and verified. It is the
 * authority: whatever the manifest says, a directory with the marker is not a finished
 * recording. A failed or interrupted recording is never deleted or overwritten.
 *
 * **Threads.** All I/O is blocking and runs on the caller's thread, which is the engine's
 * output lane. Give the engine a `closeTimeoutMillis` of [CLOSE_TIMEOUT_MILLIS], because
 * `close` reads every file again.
 */
class FileRecordingSink internal constructor(
    rootDirectory: File,
    private val files: SinkFiles,
    private val freeBytes: (File) -> Long,
) : RecordingSink {
    constructor(rootDirectory: File) : this(rootDirectory, SinkFiles.DEFAULT, { it.usableSpace })

    private val recordingsDirectory = File(rootDirectory, RecordingFiles.DIRECTORY)

    private class Table(
        val name: String,
        val header: List<String>,
    ) {
        val pending = ByteArrayOutputStream()
        var pendingRows = 0L
        var persistedRows = 0L

        fun add(row: String) {
            pending.write(row.toByteArray(Charsets.UTF_8))
            pendingRows++
        }
    }

    private val packets = Table(RecordingFiles.PACKETS, PACKET_HEADER)
    private val samples = Table(RecordingFiles.SAMPLES, SAMPLE_HEADER)
    private val events = Table(RecordingFiles.EVENTS, EVENT_HEADER)

    /** Packets first, so the file never holds a sample whose packet is missing. */
    private val tables = listOf(packets, samples, events)

    private var record: RecordingRecord? = null
    private var broken = false
    private var closed = false
    private var lastFlushNanos = 0L

    /** The recording directory, once [open] created it. */
    @Volatile var directory: File? = null
        private set

    override suspend fun open(record: RecordingRecord) {
        check(this.record == null) { "a file sink records once" }
        this.record = record
        val owner = ownerDirectory(record.ownership)
        if (!owner.isDirectory && !owner.mkdirs()) throw IOException("cannot create the recording directory")
        if (owner.canonicalFile.parentFile != recordingsDirectory.canonicalFile) throw IOException("unsafe recording directory")
        if (freeBytes(owner) < MIN_FREE_BYTES) throw IOException("not enough free storage")
        val target = File(owner, record.metadata.recordingId.toString())
        // mkdir fails if it exists, so an earlier recording is never touched.
        if (!target.mkdir()) throw IOException(if (target.exists()) "recording already exists" else "cannot create the recording directory")
        directory = target
        lastFlushNanos = record.metadata.monotonicStartNanos
        try {
            writeNew(File(target, RecordingFiles.INCOMPLETE), "")
            replace(RecordingFiles.MANIFEST, manifestJson(record, null, failed = false))
            tables.forEach { append(File(target, it.name), csvRow(it.header).toByteArray(), sync = false) }
        } catch (e: Exception) {
            removeFailedStart()
            throw e
        }
    }

    override suspend fun writePacket(packet: RawSensorPacket) {
        val start = writable(packet.recordingId)
        packets.add(packetRow(packet, start))
        flushIfDue(packet.receivedAtNanos)
    }

    override suspend fun writeSample(sample: DecodedSensorSample) {
        val start = writable(sample.recordingId)
        samples.add(sampleRow(sample, start))
        flushIfDue(sample.receivedAtNanos)
    }

    override suspend fun writeEvent(event: RecordingEvent) {
        val start = writable(event.recordingId)
        events.add(eventRow(event, start))
        try {
            flush(sync = false)
        } catch (e: Exception) {
            // The engine does not close a sink whose start failed.
            if (event.type == RecordingEventType.RECORDING_STARTED) removeFailedStart()
            throw e
        }
        lastFlushNanos = event.atMonotonicNanos
    }

    override suspend fun close(summary: RecordingSummary) {
        val record = checkNotNull(record) { "the sink was not opened" }
        val target = checkNotNull(directory) { "the sink was not opened" }
        check(!closed) { "the sink is already closed" }
        closed = true
        val context = currentCoroutineContext()
        try {
            if (broken) throw IOException("an earlier write failed")
            flush(sync = true)
            writeResults(record, summary, failed = false)
            val checksums = RecordingFiles.CHECKSUMMED.joinToString("") {
                "${RecordingVerifier.sha256(File(target, it)) { context.ensureActive() }}  $it\n"
            }
            replace(RecordingFiles.CHECKSUMS, checksums)
            val report = RecordingVerifier.verify(target, finalizing = true) { context.ensureActive() }
            if (!report.isValid) throw IOException("verification failed: ${report.problems}")
            val stats = summary.stats
            val persisted = tables.map { it.persistedRows }
            if (persisted != tables.map { report.rows[it.name] } || persisted != listOf(stats.packetsWritten, stats.samplesWritten, stats.eventsWritten)) {
                throw IOException("the files do not hold the rows that were written")
            }
            // If the engine gave up waiting it already reported FAILED: keep the marker.
            context.ensureActive()
            if (summary.state == RecordingState.COMPLETED && !File(target, RecordingFiles.INCOMPLETE).delete()) {
                throw IOException("cannot remove the incomplete marker")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            broken = true
            // Best effort: record the failure. Checksums of a failed finalization would vouch for nothing.
            runCatching { File(target, RecordingFiles.CHECKSUMS).delete() }
            runCatching { writeResults(record, summary, failed = true) }.onFailure(e::addSuppressed)
            throw e
        }
    }

    private fun writeResults(
        record: RecordingRecord,
        summary: RecordingSummary,
        failed: Boolean,
    ) {
        replace(RecordingFiles.MANIFEST, manifestJson(record, summary, failed))
        val persisted = PersistedCounts(packets.persistedRows, samples.persistedRows, events.persistedRows)
        replace(RecordingFiles.QUALITY, qualityJson(summary, persisted, failed))
    }

    /** Returns the recording's start time, or throws when nothing more may be written. */
    private fun writable(recordingId: java.util.UUID): Long {
        val metadata = checkNotNull(record) { "the sink was not opened" }.metadata
        check(!closed) { "the sink is closed" }
        require(recordingId == metadata.recordingId) { "row of another recording" }
        // After a failure a file may end in a partial row: appending would hide it mid-file.
        if (broken) throw IOException("an earlier write failed")
        return metadata.monotonicStartNanos
    }

    private fun flushIfDue(atNanos: Long) {
        if (tables.sumOf { it.pending.size() } < FLUSH_BYTES && atNanos - lastFlushNanos < FLUSH_NANOS) return
        flush(sync = false)
        lastFlushNanos = atNanos
    }

    private fun flush(sync: Boolean) {
        val target = checkNotNull(directory) { "the sink was not opened" }
        try {
            for (table in tables) {
                if (table.pendingRows == 0L && !sync) continue
                append(File(target, table.name), table.pending.toByteArray(), sync)
                // Counted only after the file closed without an error.
                table.persistedRows += table.pendingRows
                table.pendingRows = 0
                table.pending.reset()
            }
        } catch (e: Exception) {
            broken = true
            throw e
        }
    }

    private fun append(
        file: File,
        bytes: ByteArray,
        sync: Boolean,
    ) {
        files.append(file).use {
            it.write(bytes)
            if (sync) it.sync()
        }
    }

    private fun writeNew(
        file: File,
        text: String,
    ) = append(file, text.toByteArray(Charsets.UTF_8), sync = true)

    /** Writes a temporary file and renames it over [name], so readers see the old or the new text. */
    private fun replace(
        name: String,
        text: String,
    ) {
        val target = checkNotNull(directory)
        val temporary = File(target, "$name.tmp")
        try {
            temporary.delete()
            writeNew(temporary, text)
            val destination = File(target, name).toPath()
            try {
                Files.move(temporary.toPath(), destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
    }

    /** Removes a directory this instance created and that holds no measurement. */
    private fun removeFailedStart() {
        broken = true
        val target = directory ?: return
        target.listFiles().orEmpty().forEach { it.delete() }
        if (target.delete()) directory = null
    }

    private fun ownerDirectory(ownership: RecordingOwnership): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("kinetism-recording-owner:${ownership.ownerAccountRef}".toByteArray(Charsets.UTF_8))
        return File(recordingsDirectory, digest.take(16).joinToString("") { "%02x".format(java.util.Locale.ROOT, it) })
    }

    companion object {
        const val CLOSE_TIMEOUT_MILLIS = 30_000L
        internal const val FLUSH_BYTES = 32 * 1024
        internal const val FLUSH_NANOS = 1_000_000_000L
        internal const val MIN_FREE_BYTES = 10L * 1024 * 1024

        /** The production sink: app-private storage that is left out of backups. */
        fun inAppStorage(context: Context): FileRecordingSink = FileRecordingSink(context.noBackupFilesDir)

        /** The directory of one recording made by [inAppStorage], or null. Reads the file system. */
        fun findInAppStorage(
            context: Context,
            recordingId: java.util.UUID,
        ): File? = File(context.noBackupFilesDir, RecordingFiles.DIRECTORY)
            .listFiles()
            .orEmpty()
            .map { File(it, recordingId.toString()) }
            .firstOrNull { it.isDirectory }
    }
}

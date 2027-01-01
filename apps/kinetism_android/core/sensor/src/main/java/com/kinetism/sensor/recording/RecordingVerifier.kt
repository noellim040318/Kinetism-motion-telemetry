package com.kinetism.sensor.recording

import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class VerificationProblemKind {
    /** The incomplete marker is present: recording or finalization did not finish normally. */
    INCOMPLETE,
    MISSING_FILE,
    MODIFIED_FILE,
    INVALID_CHECKSUM_ENTRY,

    /** A checksum entry names anything but the expected files. */
    UNEXPECTED_PATH,
    UNEXPECTED_FILE,

    /** A file names another recording than its directory. */
    ID_MISMATCH,

    /** A CSV file ends in the middle of a row. */
    PARTIAL_ROW,
}

data class VerificationProblem(
    val kind: VerificationProblemKind,
    val file: String? = null,
)

data class VerificationReport(
    val problems: List<VerificationProblem>,
    /** Data rows of each CSV file that exists. */
    val rows: Map<String, Long>,
) {
    val isValid: Boolean get() = problems.isEmpty()
}

/**
 * Checks one recording directory against its checksum file. Reads in fixed-size chunks. The
 * checksums detect accidental change and corruption; they are not a signature and do not stop
 * deliberate tampering.
 */
object RecordingVerifier {
    private const val SMALL_FILE_LIMIT = 1L shl 20
    private val ENTRY = Regex("^([0-9a-f]{64}) {2}(.+)$")
    private val CSV = listOf(RecordingFiles.PACKETS, RecordingFiles.SAMPLES, RecordingFiles.EVENTS)

    fun verify(directory: File): VerificationReport = verify(directory, finalizing = false) {}

    /** [finalizing] tolerates the marker. [checkpoint] runs per chunk so a caller can cancel. */
    internal fun verify(
        directory: File,
        finalizing: Boolean,
        checkpoint: () -> Unit,
    ): VerificationReport {
        val problems = mutableListOf<VerificationProblem>()
        val rows = mutableMapOf<String, Long>()

        fun problem(
            kind: VerificationProblemKind,
            file: String? = null,
        ) = problems.add(VerificationProblem(kind, file))

        if (!directory.isDirectory) return VerificationReport(listOf(VerificationProblem(VerificationProblemKind.MISSING_FILE)), rows)
        val expected = RecordingFiles.CHECKSUMMED + RecordingFiles.CHECKSUMS
        directory.list().orEmpty().sorted().forEach {
            if (it == RecordingFiles.INCOMPLETE) {
                if (!finalizing) problem(VerificationProblemKind.INCOMPLETE, it)
            } else if (it !in expected) {
                problem(VerificationProblemKind.UNEXPECTED_FILE, it)
            }
        }

        val listed = mutableMapOf<String, String>()
        val checksums = File(directory, RecordingFiles.CHECKSUMS)
        if (!checksums.isFile) {
            problem(VerificationProblemKind.MISSING_FILE, RecordingFiles.CHECKSUMS)
        } else if (checksums.length() > SMALL_FILE_LIMIT) {
            problem(VerificationProblemKind.INVALID_CHECKSUM_ENTRY, RecordingFiles.CHECKSUMS)
        } else {
            checksums.readLines().forEach { line ->
                val match = ENTRY.matchEntire(line)
                val name = match?.groupValues?.get(2)
                if (match == null || name == null) {
                    problem(VerificationProblemKind.INVALID_CHECKSUM_ENTRY)
                } else if (name !in RecordingFiles.CHECKSUMMED) {
                    problem(VerificationProblemKind.UNEXPECTED_PATH, name)
                } else if (listed.put(name, match.groupValues[1]) != null) {
                    problem(VerificationProblemKind.INVALID_CHECKSUM_ENTRY, name)
                }
            }
            (RecordingFiles.CHECKSUMMED - listed.keys).forEach { problem(VerificationProblemKind.INVALID_CHECKSUM_ENTRY, it) }
        }

        val id = directory.name
        for (name in RecordingFiles.CHECKSUMMED) {
            val file = File(directory, name)
            if (!file.isFile) {
                problem(VerificationProblemKind.MISSING_FILE, name)
                continue
            }
            val scan = scan(file, if (name in CSV) "$id,".toByteArray() else null, checkpoint)
            if (listed[name] != null && listed[name] != scan.sha256) problem(VerificationProblemKind.MODIFIED_FILE, name)
            if (name in CSV) {
                rows[name] = scan.rows
                if (!scan.prefixesMatch) problem(VerificationProblemKind.ID_MISMATCH, name)
                if (!scan.endsWithNewline) problem(VerificationProblemKind.PARTIAL_ROW, name)
            } else if (file.length() > SMALL_FILE_LIMIT || !file.readText().contains("\"recordingId\": \"$id\"")) {
                problem(VerificationProblemKind.ID_MISMATCH, name)
            }
        }
        return VerificationReport(problems, rows)
    }

    internal fun sha256(
        file: File,
        checkpoint: () -> Unit = {},
    ): String = scan(file, null, checkpoint).sha256

    private class Scan(
        val sha256: String,
        val rows: Long,
        val prefixesMatch: Boolean,
        val endsWithNewline: Boolean,
    )

    /** One pass: digest, data rows after the header and whether each row starts with [prefix]. */
    private fun scan(
        file: File,
        prefix: ByteArray?,
        checkpoint: () -> Unit,
    ): Scan {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var lines = 0L
        var column = 0
        var matches = true
        var last = 0.toByte()
        file.inputStream().use { input ->
            while (true) {
                checkpoint()
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("no progress reading a recording file")
                digest.update(buffer, 0, count)
                for (i in 0 until count) {
                    val byte = buffer[i]
                    last = byte
                    if (prefix != null && lines > 0 && column < prefix.size && byte != prefix[column]) matches = false
                    column++
                    if (byte == '\n'.code.toByte()) {
                        lines++
                        column = 0
                    }
                }
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
        return Scan(hex, (lines - 1).coerceAtLeast(0), matches, last == '\n'.code.toByte())
    }
}

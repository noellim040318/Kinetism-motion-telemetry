package com.kinetism.app.demo

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.kinematics.FRESH_DATA_SECONDS
import com.kinetism.domain.kinematics.skeletonWithHand
import com.kinetism.domain.math.Vec3
import com.kinetism.domain.math.toDegrees
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/*
 * Recorded demonstration sessions: the calibrated arm pose as it was measured, one JSON line
 * per event, appended while the exercise runs. A session without its closing line was
 * interrupted. This is not the research recorder and holds no research data.
 */

/** A pose is shown this long after its measurement; past it, the arm is not measured. */
val GAP_MS: Long = (FRESH_DATA_SECONDS * 1000f).toLong()

@Serializable
data class SessionHeader(
    val id: String = UUID.randomUUID().toString(),
    val patientId: String,
    val exerciseKey: String,
    val title: String,
    val movement: String,
    val planVersion: Int?,
    val side: String,
    val source: String,
    val startedAt: String,
    val headingMeasured: Boolean,
    val rotationCalibrated: Boolean,
)

/** One measured pose. Directions are body-frame unit vectors; the quaternions are w,x,y,z. */
@Serializable
data class PoseSample(
    val t: Long,
    val upper: List<Double>,
    /** Null: the forearm sensor did not report. */
    val forearm: List<Double>? = null,
    val palm: List<Double>? = null,
    val rawUpper: List<Double>? = null,
    val rawForearm: List<Double>? = null,
)

/** "rep", "pause", "resume", "confirm", "step". */
@Serializable
data class SessionMark(
    val t: Long,
    val kind: String,
    val label: String = "",
)

@Serializable
data class SessionEnd(
    val status: String,
    val durationMs: Long,
    val reps: Int,
    val repsTarget: Int,
    val scorePercent: Double? = null,
    val summary: String = "",
) {
    companion object {
        const val COMPLETED = "completed"
        const val STOPPED = "stopped"
        const val PAIN = "stopped_pain"
        const val INTERRUPTED = "interrupted"
    }
}

@Serializable
private data class Line(
    val header: SessionHeader? = null,
    val pose: PoseSample? = null,
    val mark: SessionMark? = null,
    val end: SessionEnd? = null,
)

data class RecordedSession(
    val header: SessionHeader,
    val samples: List<PoseSample>,
    val marks: List<SessionMark>,
    val end: SessionEnd?,
) {
    val status: String get() = end?.status ?: SessionEnd.INTERRUPTED
    val durationMs: Long get() = maxOf(end?.durationMs ?: 0L, samples.lastOrNull()?.t ?: 0L, marks.lastOrNull()?.t ?: 0L)
    val forearmEverMissing: Boolean get() = samples.any { it.forearm == null }
    val gaps: Int get() = samples.zipWithNext().count { (a, b) -> b.t - a.t >= GAP_MS }
}

private val sessionJson =
    Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

class DemoSessionStore(
    private val directory: File,
) {
    fun begin(
        header: SessionHeader,
        nowNanos: Long,
    ): SessionRecorder {
        directory.mkdirs()
        return SessionRecorder(File(directory, "${header.id}.jsonl"), header, nowNanos)
    }

    /** Newest first. Empty for anyone but the patient's linked physiotherapist. */
    fun sessions(
        viewer: DemoViewer,
        patientId: String,
    ): List<RecordedSession> {
        if (!viewer.isLinkedPhysio(patientId)) return emptyList()
        return directory
            .listFiles { f -> f.name.endsWith(".jsonl") }
            .orEmpty()
            .mapNotNull(::read)
            .filter { it.header.patientId == patientId }
            .sortedByDescending { it.header.startedAt }
    }

    fun session(
        viewer: DemoViewer,
        patientId: String,
        id: String,
    ): RecordedSession? = sessions(viewer, patientId).firstOrNull { it.header.id == id }

    fun exists(id: String): Boolean = File(directory, "$id.jsonl").exists()

    private fun evaluationFile(id: String) = File(directory, "$id.eval.json")

    fun saveEvaluation(evaluation: SessionEvaluation) {
        directory.mkdirs()
        evaluationFile(evaluation.sessionId).writeText(sessionJson.encodeToString(SessionEvaluation.serializer(), evaluation))
    }

    /**
     * The evaluations of [patientId], newest first: for the linked physiotherapist or the
     * patient. The movement itself stays with [sessions].
     */
    fun evaluations(
        viewer: DemoViewer,
        patientId: String,
    ): List<SessionEvaluation> {
        if (!viewer.maySeeProgress(patientId)) return emptyList()
        return directory
            .listFiles { f -> f.name.endsWith(".eval.json") }
            .orEmpty()
            .mapNotNull { runCatching { sessionJson.decodeFromString(SessionEvaluation.serializer(), it.readText()) }.getOrNull() }
            .filter { it.patientId == patientId }
            .sortedByDescending { it.startedAt }
    }

    /** A line cut off by a crash is skipped; the rest of the session is kept. */
    private fun read(file: File): RecordedSession? {
        var header: SessionHeader? = null
        var end: SessionEnd? = null
        val samples = mutableListOf<PoseSample>()
        val marks = mutableListOf<SessionMark>()
        for (text in file.readLines()) {
            val line = runCatching { sessionJson.decodeFromString(Line.serializer(), text) }.getOrNull() ?: continue
            line.header?.let { header = it }
            line.pose?.let(samples::add)
            line.mark?.let(marks::add)
            line.end?.let { end = it }
        }
        return header?.let { RecordedSession(it, samples, marks, end) }
    }
}

/** Writes one session as it happens. Times are relative to the start. */
class SessionRecorder(
    file: File,
    val header: SessionHeader,
    private val startNanos: Long,
) {
    private val out = file.bufferedWriter()
    private var open = true
    private var lastFlushMs = 0L

    init {
        write(Line(header = header))
        out.flush()
    }

    /** Milliseconds from the start of the recording to [nanos]. */
    fun millis(nanos: Long) = ((nanos - startNanos) / 1_000_000L).coerceAtLeast(0L)

    private fun write(line: Line) {
        out.write(sessionJson.encodeToString(Line.serializer(), line))
        out.newLine()
    }

    fun sample(
        nanos: Long,
        sample: PoseSample,
    ) {
        if (!open) return
        val t = millis(nanos)
        write(Line(pose = sample.copy(t = t)))
        if (t - lastFlushMs >= 1000L) {
            lastFlushMs = t
            out.flush()
        }
    }

    fun mark(
        nanos: Long,
        kind: String,
        label: String = "",
    ) {
        if (!open) return
        write(Line(mark = SessionMark(millis(nanos), kind, label)))
    }

    fun finish(
        nanos: Long,
        status: String,
        reps: Int,
        repsTarget: Int,
        scorePercent: Double? = null,
        summary: String = "",
    ) {
        if (!open) return
        write(Line(end = SessionEnd(status, millis(nanos), reps, repsTarget, scorePercent, summary)))
        close()
    }

    /** Closes the file without an end line: the session stays marked as interrupted. */
    fun close() {
        if (!open) return
        open = false
        out.close()
    }
}

private fun List<Double>.vec(): Vec3 = Vec3(this[0], this[1], this[2])

/** The measured pose at a moment of the recording, or what is missing. Nothing is interpolated. */
class Replay(
    val session: RecordedSession,
) {
    private val side = Side.fromKey(session.header.side) ?: Side.DEFAULT

    /** Index of the last sample at or before [ms], or -1. */
    fun indexAt(ms: Long): Int {
        var low = 0
        var high = session.samples.size
        while (low < high) {
            val mid = (low + high) / 2
            if (session.samples[mid].t <= ms) low = mid + 1 else high = mid
        }
        return low - 1
    }

    fun sampleAt(ms: Long): PoseSample? = session.samples.getOrNull(indexAt(ms))?.takeIf { ms - it.t < GAP_MS }

    /** The next or previous recorded pose from [ms]. */
    fun step(
        ms: Long,
        forward: Boolean,
    ): Long {
        val i = indexAt(ms)
        val target =
            if (forward) {
                session.samples.getOrNull(i + 1)
            } else if (i >= 0 && session.samples[i].t < ms) {
                session.samples[i]
            } else {
                session.samples.getOrNull(i - 1)
            }
        return target?.t ?: if (forward) session.durationMs else 0L
    }

    fun skeleton(sample: PoseSample): ArmSkeleton {
        val forearm = sample.forearm?.vec()
        return skeletonWithHand(sample.upper.vec(), forearm, sample.palm?.vec() ?: Vec3.Y, side)
    }

    fun elevationDeg(sample: PoseSample): Double = sample.upper.vec().angleTo(Vec3.DOWN).toDegrees()

    fun elbowDeg(sample: PoseSample): Double? = sample.forearm?.let { sample.upper.vec().angleTo(it.vec()).toDegrees() }
}

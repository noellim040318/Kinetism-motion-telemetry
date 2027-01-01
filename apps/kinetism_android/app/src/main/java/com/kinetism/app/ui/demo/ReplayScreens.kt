package com.kinetism.app.ui.demo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kinetism.app.demo.Outcome
import com.kinetism.app.demo.RecordedSession
import com.kinetism.app.demo.Replay
import com.kinetism.app.demo.SAMPLE_LABEL
import com.kinetism.app.demo.SessionEnd
import com.kinetism.app.demo.SessionEvaluation
import com.kinetism.app.ui.PhysioDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.data.backend.Timestamps
import com.kinetism.domain.clinical.Side
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.LoadingBox
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val WHEN = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.ROOT)

private fun whenLabel(at: String): String = Timestamps.parse(at)?.atZone(ZoneId.systemDefault())?.let(WHEN::format) ?: at

internal fun timeLabel(ms: Long): String = String.format(Locale.ROOT, "%d:%04.1f", ms / 60_000, (ms % 60_000) / 1000.0)

internal fun statusLabel(status: String): String = when (status) {
    SessionEnd.COMPLETED -> "Completed"
    SessionEnd.STOPPED -> "Stopped early"
    SessionEnd.PAIN -> "Stopped: it hurt"
    else -> "Interrupted"
}

/** The patient's recorded sessions, read off the main thread; null while loading. */
@Composable
private fun sessionsOf(
    deps: PhysioDeps,
    patientId: String,
): List<RecordedSession>? {
    val sessions by produceState<List<RecordedSession>?>(null, deps, patientId) {
        val viewer = deps.container.demoViewer()
        value = withContext(Dispatchers.IO) { viewer?.let { deps.container.demoSessions.sessions(it, patientId) }.orEmpty() }
    }
    return sessions
}

@Composable
fun ExerciseHistoryScreen(
    deps: PhysioDeps,
    patientId: String,
    onReplay: (String) -> Unit,
    onBack: () -> Unit,
) {
    val sessions = sessionsOf(deps, patientId)
    val outcomes =
        remember(sessions) {
            deps.container.demoViewer()?.let { deps.container.demoSessions.evaluations(it, patientId) }.orEmpty().associateBy { it.sessionId }
        }
    KScaffold(title = "Exercise history", onBack = onBack) {
        if (sessions == null) {
            LoadingBox(Modifier.height(220.dp))
        } else if (sessions.isEmpty()) {
            EmptyState("No recordings yet", "A recording appears here after the patient does an exercise in the demo.")
        } else {
            for (s in sessions) {
                KCard(Modifier.fillMaxWidth(), onClick = { onReplay(s.header.id) }) {
                    Text(s.header.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${whenLabel(s.header.startedAt)} · ${statusLabel(s.status)} · ${timeLabel(s.durationMs)}" +
                            (s.end?.let { " · ${it.reps} of ${it.repsTarget} reps" } ?: ""),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Kin.Muted,
                    )
                    val e = outcomes[s.header.id]
                    Text(
                        e?.let { found -> Outcome.entries.joinToString(" · ") { "${found.count(it)} ${it.label.lowercase()}" } }
                            ?: "Outcomes unavailable for this recording",
                        style = MaterialTheme.typography.bodySmall,
                        color = Kin.Muted,
                    )
                    if (e?.isSample == true) {
                        Text(SAMPLE_LABEL, style = MaterialTheme.typography.bodySmall, color = Kin.Warn)
                    } else if (s.header.source == "simulator") {
                        Text("Simulator data", style = MaterialTheme.typography.bodySmall, color = Kin.Warn)
                    }
                }
            }
        }
    }
}

private val SPEEDS = listOf(0.25, 0.5, 1.0, 2.0)

@Composable
fun ReplayScreen(
    deps: PhysioDeps,
    patientId: String,
    sessionId: String,
    onBack: () -> Unit,
    /** Open paused at this moment; null: at the first pose. */
    atMs: Long? = null,
) {
    val sessions = sessionsOf(deps, patientId)
    val session = sessions?.firstOrNull { it.header.id == sessionId }
    if (session == null) {
        KScaffold(title = "Replay", onBack = onBack) {
            if (sessions == null) LoadingBox(Modifier.height(220.dp)) else EmptyState("Recording not found", "Open the history again.")
        }
        return
    }
    val evaluation =
        remember(session) {
            deps.container.demoViewer()?.let { deps.container.demoSessions.evaluations(it, patientId) }.orEmpty().firstOrNull { it.sessionId == sessionId }
        }
    Player(session, evaluation, atMs, onBack)
}

@Composable
private fun Player(
    session: RecordedSession,
    evaluation: SessionEvaluation?,
    atMs: Long?,
    onBack: () -> Unit,
) {
    val replay = remember(session) { Replay(session) }
    val duration = session.durationMs
    val first = session.samples.firstOrNull()?.t?.toDouble() ?: 0.0
    var position by remember(session) { mutableDoubleStateOf(atMs?.toDouble()?.coerceAtLeast(first) ?: first) }
    var playing by remember { mutableStateOf(false) }
    var speed by remember { mutableDoubleStateOf(1.0) }
    LaunchedEffect(playing) {
        var last = 0L
        while (playing) {
            val now = withFrameNanos { it }
            if (last != 0L) {
                position = (position + (now - last) / 1_000_000.0 * speed).coerceAtMost(duration.toDouble())
                if (position >= duration) playing = false
            }
            last = now
        }
    }
    val ms = position.toLong()
    val sample = replay.sampleAt(ms)
    val side = Side.fromKey(session.header.side) ?: Side.DEFAULT

    fun seek(to: Long) {
        playing = false
        position = to.coerceIn(0L, duration).toDouble()
    }
    KScaffold(title = session.header.title, subtitle = "${whenLabel(session.header.startedAt)} · ${statusLabel(session.status)}", onBack = onBack) {
        if (evaluation?.isSample == true) {
            Banner("$SAMPLE_LABEL: not a real person's movement.", tone = Tone.WARN)
        } else if (session.header.source == "simulator") {
            Banner("Simulator data: not a real person's movement.", tone = Tone.WARN)
        }
        if (session.status == SessionEnd.INTERRUPTED) Banner("This recording was interrupted and may be incomplete.", tone = Tone.WARN)
        FigureView(side, { sample?.let(replay::skeleton) }, height = 340.dp, frame = { position.toLong() })
        if (sample == null) Banner("Not measured at this moment.", tone = Tone.WARN)
        KCard(Modifier.fillMaxWidth()) {
            KeyValue("Upper arm from hanging", sample?.let { "${replay.elevationDeg(it).roundToInt()}°" } ?: "Not measured")
            KeyValue("Elbow bend", sample?.let(replay::elbowDeg)?.let { "${it.roundToInt()}°" } ?: "Not measured")
            KeyValue("Time", "${timeLabel(ms)} of ${timeLabel(duration)}")
        }
        Slider(
            value = if (duration > 0) (position / duration).toFloat() else 0f,
            onValueChange = { seek((it * duration).toLong()) },
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Timeline" },
        )
        val reps = session.marks.filter { it.kind == "rep" }
        val tick = Kin.Accent
        val gap = Kin.Warn
        val attempts = evaluation?.attempts.orEmpty()
        val spans = attempts.map { it to outcomeColor(it.outcome) }
        Canvas(Modifier.fillMaxWidth().height(10.dp).semantics { contentDescription = "${reps.size} repetition markers" }) {
            if (duration <= 0) return@Canvas
            for ((a, color) in spans) {
                val from = size.width * a.startMs / duration
                val to = size.width * a.endMs / duration
                drawRect(color, Offset(from, 0f), Size((to - from).coerceAtLeast(3f), size.height / 3))
            }
            for (r in reps) {
                val x = size.width * r.t / duration
                drawLine(tick, Offset(x, 0f), Offset(x, size.height), strokeWidth = 4f)
            }
            for ((a, b) in session.samples.zipWithNext()) {
                if (b.t - a.t >= com.kinetism.app.demo.GAP_MS) {
                    drawLine(gap, Offset(size.width * a.t / duration, size.height / 2), Offset(size.width * b.t / duration, size.height / 2), strokeWidth = 4f)
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            SecondaryButton("Previous frame", { seek(replay.step(ms, false)) }, Modifier.weight(1f))
            SecondaryButton("Next frame", { seek(replay.step(ms, true)) }, Modifier.weight(1f))
        }
        PrimaryButton(
            if (playing) "Pause" else "Play",
            {
                if (!playing && ms >= duration) position = first
                playing = !playing
            },
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (s in SPEEDS) {
                FilterChip(selected = speed == s, onClick = { speed = s }, label = { Text("${if (s < 1) s.toString() else s.toInt().toString()}x") })
            }
        }
        attempts.lastOrNull { it.startMs <= ms && ms <= it.endMs }?.let {
            Text(
                "Attempt ${it.index}: ${it.outcome.label}. " + it.reasons.joinToString(" ") { r -> r.text },
                style = MaterialTheme.typography.titleSmall,
                color = outcomeColor(it.outcome),
            )
        }
        if (attempts.isNotEmpty()) {
            for (a in attempts) AttemptRow(a) { seek(a.startMs) }
        } else if (reps.isNotEmpty()) {
            FlowRow {
                reps.forEachIndexed { i, r -> QuietButton("Rep ${i + 1} · ${timeLabel(r.t)}", { seek(r.t) }) }
            }
        }
        for (m in session.marks.filter { it.kind == "confirm" }) {
            Text("${timeLabel(m.t)} Physiotherapist confirmed: ${m.label}", style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
        }
        session.end?.summary?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        if (session.forearmEverMissing) {
            Banner("The forearm sensor was missing for part of this session: elbow compensation could not be assessed there.", tone = Tone.WARN)
        }
        if (session.gaps > 0) Banner("${session.gaps} gap(s) in the measurement. Nothing is filled in.", tone = Tone.WARN)
        if (!session.header.headingMeasured) Banner("Calibrated without the forward pose: the arm's direction is estimated.", tone = Tone.INFO)
        Text(
            "Only the arm was measured. The head, trunk, legs and other arm are a still backdrop.",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Faint,
        )
    }
}

package com.kinetism.app.ui.demo

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.kinetism.app.AppContainer
import com.kinetism.app.demo.Attempt
import com.kinetism.app.demo.Outcome
import com.kinetism.app.demo.SAMPLE_LABEL
import com.kinetism.app.demo.SessionEnd
import com.kinetism.app.demo.SessionEvaluation
import com.kinetism.app.demo.totals
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.data.backend.Timestamps
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.LoadingBox
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ROOT)
private val RANGES = listOf(0L to "All dates", 7L to "Last 7 days", 30L to "Last 30 days")
private const val BAR_HEIGHT = 140

private fun day(at: String): String = Timestamps.parse(at)?.atZone(ZoneId.systemDefault())?.let(DAY::format) ?: at

@Composable
internal fun outcomeColor(outcome: Outcome): Color = when (outcome) {
    Outcome.COMPLETE -> Kin.Good
    Outcome.INCOMPLETE -> Kin.Warn
    Outcome.INCORRECT -> Kin.Error
    Outcome.UNASSESSABLE -> Kin.Faint
}

@Composable
private fun evaluationsOf(
    container: AppContainer,
    patientId: String,
): List<SessionEvaluation>? {
    val found by produceState<List<SessionEvaluation>?>(null, container, patientId) {
        val viewer = container.demoViewer()
        value = withContext(Dispatchers.IO) { viewer?.let { container.demoSessions.evaluations(it, patientId) }.orEmpty() }
    }
    return found
}

/** Outcome counts of one patient's demonstration exercises. */
@Composable
fun OutcomesScreen(
    container: AppContainer,
    patientId: String,
    onSession: (sessionId: String) -> Unit,
    onBack: () -> Unit,
) {
    val all = evaluationsOf(container, patientId)
    var sampleChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var exercise by rememberSaveable { mutableStateOf<String?>(null) }
    var days by rememberSaveable { mutableStateOf(0L) }
    KScaffold(title = "Exercise progress", onBack = onBack) {
        if (all == null) {
            LoadingBox(Modifier.height(220.dp))
            return@KScaffold
        }
        val sample = sampleChoice ?: (all.none { !it.isSample } && all.any { it.isSample })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !sample, onClick = { sampleChoice = false }, label = { Text("Done on this phone") })
            FilterChip(selected = sample, onClick = { sampleChoice = true }, label = { Text("Sample data") })
        }
        if (sample) Banner("Sample data: simulated demonstration recordings, not a person's performance.", tone = Tone.WARN)
        val set = all.filter { it.isSample == sample }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = exercise == null, onClick = { exercise = null }, label = { Text("All exercises") })
            for ((key, title) in set.map { it.exerciseKey to it.title }.distinctBy { it.first }) {
                FilterChip(selected = exercise == key, onClick = { exercise = key }, label = { Text(title) })
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((value, label) in RANGES) FilterChip(selected = days == value, onClick = { days = value }, label = { Text(label) })
        }
        val since = if (days == 0L) Instant.EPOCH else Instant.now().minus(Duration.ofDays(days))
        val shown =
            set.filter {
                (exercise == null || it.exerciseKey == exercise) && !(Timestamps.parse(it.startedAt) ?: Instant.EPOCH).isBefore(since)
            }
        if (shown.isEmpty()) {
            EmptyState("Nothing to show", "Outcomes appear after an exercise is done in the demonstration.")
            return@KScaffold
        }
        val t = totals(shown)
        KCard(Modifier.fillMaxWidth()) {
            KeyValue("Prescribed repetitions", "${t.prescribed}")
            KeyValue("Total attempts", "${t.attempts}")
            KeyValue("Completed", "${t.complete}")
            KeyValue("Incomplete", "${t.incomplete}")
            KeyValue("Incorrect", "${t.incorrect}")
            KeyValue("Unassessable", "${t.unassessable}")
            KeyValue("Remaining prescribed", "${t.remaining}")
        }
        KCard(Modifier.fillMaxWidth()) {
            KeyValue("Completion of assessable attempts", t.completionPercent?.let { "$it%" } ?: "Unavailable")
            KeyValue("Programme adherence", t.adherencePercent?.let { "$it%" } ?: "Unavailable")
            KeyValue("Attempts that could not be assessed", t.unassessablePercent?.let { "$it%" } ?: "Unavailable")
        }
        Text("Attempts by session", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (outcome in Outcome.entries) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).background(outcomeColor(outcome)))
                    Spacer(Modifier.width(4.dp))
                    Text(outcome.label, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val tallest = shown.maxOf { it.attempts.size }.coerceAtLeast(1)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            for (s in shown.asReversed()) {
                val spoken = "${s.title}, ${day(s.startedAt)}: " + Outcome.entries.joinToString { "${s.count(it)} ${it.label.lowercase()}" }
                Column(
                    Modifier
                        .width(76.dp)
                        .clickable(onClickLabel = "Open session", role = Role.Button) { onSession(s.sessionId) }
                        .semantics(mergeDescendants = true) { contentDescription = spoken },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Column(Modifier.height(BAR_HEIGHT.dp), verticalArrangement = Arrangement.Bottom) {
                        for (outcome in Outcome.entries.asReversed()) {
                            val n = s.count(outcome)
                            if (n > 0) {
                                Box(
                                    Modifier.width(40.dp).height((BAR_HEIGHT * n / tallest).dp).background(outcomeColor(outcome)),
                                )
                            }
                        }
                    }
                    Text(Outcome.entries.joinToString("/") { "${s.count(it)}" }, style = MaterialTheme.typography.labelMedium)
                    Text(day(s.startedAt), style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
                    Text(s.title, style = MaterialTheme.typography.bodySmall, color = Kin.Muted, maxLines = 2)
                }
            }
        }
        Text(
            "Numbers under a bar: complete / incomplete / incorrect / unassessable. Rule-based, not clinically validated.",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Faint,
        )
    }
}

internal fun attemptMeasures(a: Attempt): String = listOfNotNull(
    a.minElbowDeg?.let { "elbow ${it.roundToInt()}° to ${a.maxElbowDeg?.roundToInt()}°" },
    a.minElevationDeg?.let { "upper arm ${it.roundToInt()}° to ${a.maxElevationDeg?.roundToInt()}°" },
    a.longestHoldS.takeIf { it >= 0.5 }?.let { "held ${"%.1f".format(Locale.ROOT, it)} s" },
    a.loweringS?.let { "lowering ${"%.1f".format(Locale.ROOT, it)} s" },
    a.reproductionErrorDeg?.let { "position error ${it.roundToInt()}° arm direction" },
    a.reproductionElbowErrorDeg?.let { "${it.roundToInt()}° elbow" },
    a.driftArmLengths?.let { "drift ${"%.2f".format(Locale.ROOT, it)} arm lengths" },
).joinToString(" · ")

/** One attempt with its reasons; [onClick] opens it in the replay. */
@Composable
internal fun AttemptRow(
    attempt: Attempt,
    onClick: (() -> Unit)?,
) {
    KCard(Modifier.fillMaxWidth(), onClick = onClick) {
        Text(
            "Attempt ${attempt.index} · ${attempt.outcome.label} · ${timeLabel(attempt.startMs)}",
            style = MaterialTheme.typography.titleSmall,
            color = outcomeColor(attempt.outcome),
        )
        Text(attempt.reasons.joinToString(" ") { it.text }, style = MaterialTheme.typography.bodyMedium)
        val measures = attemptMeasures(attempt)
        if (measures.isNotEmpty()) Text(measures, style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
    }
}

/** One session's attempts. [onReplay] is null for the patient: recordings are the physiotherapist's. */
@Composable
fun OutcomeSessionScreen(
    container: AppContainer,
    patientId: String,
    sessionId: String,
    onReplay: ((atMs: Long) -> Unit)?,
    onBack: () -> Unit,
) {
    val all = evaluationsOf(container, patientId)
    val s = all?.firstOrNull { it.sessionId == sessionId }
    KScaffold(title = s?.title ?: "Session", subtitle = s?.let { day(it.startedAt) }, onBack = onBack) {
        if (s == null) {
            if (all == null) LoadingBox(Modifier.height(220.dp)) else EmptyState("Session not found", "Open the progress screen again.")
            return@KScaffold
        }
        if (s.isSample) Banner(SAMPLE_LABEL, tone = Tone.WARN)
        if (s.status == SessionEnd.PAIN) Banner("Stopped for pain. The attempt under way was not counted.", tone = Tone.WARN)
        KCard(Modifier.fillMaxWidth()) {
            KeyValue("Prescribed", "${s.sets} × ${s.reps}")
            for (outcome in Outcome.entries) KeyValue(outcome.label, "${s.count(outcome)}")
            KeyValue("Remaining prescribed", "${s.remaining}")
            s.planVersion?.let { KeyValue("Programme version", "$it") }
        }
        if (s.attempts.isEmpty()) Text("No attempts were made.")
        for (a in s.attempts) AttemptRow(a, onReplay?.let { open -> { open(a.startMs) } })
        if (onReplay != null) QuietButton("Replay from the start", { onReplay(0L) })
    }
}

package com.kinetism.app.ui.physio

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.demo.AssessedMovement
import com.kinetism.app.demo.TherapistAssessment
import com.kinetism.app.ui.PhysioDeps
import com.kinetism.app.ui.PhysioNav
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.data.backend.InviteCodes
import com.kinetism.data.backend.InviteStatus
import com.kinetism.data.backend.NewInvite
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.demo.DemoRole
import com.kinetism.data.model.InviteRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.GradeModifier
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.clinical.allowsModifier
import com.kinetism.domain.clinical.exerciseLevel
import com.kinetism.domain.clinical.formatGrade
import com.kinetism.domain.clinical.mmtTitle
import com.kinetism.domain.plans.PlanStatus
import com.kinetism.ui.charts.ChartPoint
import com.kinetism.ui.charts.LineChart
import com.kinetism.ui.charts.Series
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.GradeBadge
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.StatTile
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import com.kinetism.ui.theme.KinType
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

@Composable
fun PatientDetailScreen(
    deps: PhysioDeps,
    patientId: String,
    nav: PhysioNav,
) {
    val repo = deps.repository
    val found by remember(repo, patientId) { repo.patient(patientId).map { Found(it) } }.collectAsStateWithLifecycle(initialValue = null)
    val patient = found?.value
    if (patient == null) {
        KScaffold(title = "Patient", onBack = nav.back) {
            if (found == null) {
                LoadingRow("Loading patient…")
            } else {
                EmptyState("Patient not found", "This patient is not on this phone. Refresh the patient list; they may have been reassigned.")
            }
        }
        return
    }
    PatientDetail(deps, patient, nav)
}

private enum class DetailDialog { REMINDER, CLINIC_GRADE }

@Composable
private fun PatientDetail(
    deps: PhysioDeps,
    patient: PatientRow,
    nav: PhysioNav,
) {
    val repo = deps.repository
    val id = patient.id
    val assessments by remember(repo, id) { repo.assessments(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val measurements by remember(repo, id) { repo.measurements(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val plans by remember(repo, id) { repo.plans(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val games by remember(repo, id) { repo.gameSessions(id) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val invites by remember(repo) { repo.invites() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val sync by repo.syncState.collectAsStateWithLifecycle()
    val zone = remember { ZoneId.systemDefault() }
    val now = remember(assessments, measurements, plans, games, invites, sync) { Instant.now() }
    val overview = remember(patient, assessments, measurements, plans, games, now) { PatientFlags.compute(patient, assessments, measurements, plans, games, now, zone) }
    val activity = remember(games, now) { PatientFlags.activity(games, now) }
    var dialog by rememberSaveable { mutableStateOf<DetailDialog?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val refresher = rememberRefresher(repo)

    KScaffold(
        title = patient.fullName,
        subtitle = patient.patientCode,
        onBack = nav.back,
        actions = {
            IconButton(onClick = refresher::refresh, enabled = !refresher.refreshing) {
                Icon(Icons.Filled.Refresh, contentDescription = if (refresher.refreshing) "Refreshing" else "Refresh")
            }
        },
    ) {
        notice?.let { Banner(it, tone = Tone.GOOD, actionLabel = "OK", onAction = { notice = null }) }
        HeaderCard(overview, now, zone)
        if (deps.container.demoViewer()?.isLinkedPhysio(patient.id) == true) {
            PrimaryButton("Assessment and programme", { nav.toProgramme(patient.id) })
            SecondaryButton("Exercise history and replay", { nav.toHistory(patient.id) }, Modifier.fillMaxWidth())
            SecondaryButton("Exercise progress", { nav.toOutcomes(patient.id) }, Modifier.fillMaxWidth())
            SecondaryButton("Open as this patient (demo)", {
                deps.container.demoPatientId = patient.id
                deps.container.startDemo(DemoRole.PATIENT)
            }, Modifier.fillMaxWidth())
            LaunchedEffect(patient.id) { deps.container.demoPatientId = patient.id }
        }
        if (!patient.linked) InviteCard(deps, patient, invites, now, zone)
        AttentionCard(overview, zone, nav, onReminder = if (patient.linked) ({ dialog = DetailDialog.REMINDER }) else null)
        val entered = deps.container.demoViewer()?.let { deps.container.demoRecords.assessments(it, patient.id).lastOrNull() }
        entered?.let { EnteredGradesCard(it, zone) }
        GradesCard(overview, zone, nav)
        PlanCard(plans, now, zone, patient, nav, demo = deps.isDemo)
        ActivityCard(activity, now, zone)
        ActionsCard(patient, nav, onReminder = { dialog = DetailDialog.REMINDER }, onClinicGrade = { dialog = DetailDialog.CLINIC_GRADE })
        ProfileCard(deps, patient, onSaved = { notice = "Profile saved." })
        Spacer(Modifier.height(24.dp))
    }

    when (dialog) {
        DetailDialog.REMINDER -> {
            ReminderDialog(deps, patient, onDismiss = { dialog = null }) {
                dialog = null
                notice = "Reminder sent to ${displayName(patient.fullName)}."
            }
        }

        DetailDialog.CLINIC_GRADE -> {
            ClinicGradeDialog(deps, patient, onDismiss = { dialog = null }) { message ->
                dialog = null
                notice = message
            }
        }

        null -> {}
    }
}

@Composable
private fun HeaderCard(
    overview: PatientOverview,
    now: Instant,
    zone: ZoneId,
) {
    val p = overview.patient
    KCard(Modifier.fillMaxWidth()) {
        Text(p.fullName, style = MaterialTheme.typography.headlineSmall)
        Text("${p.patientCode} · ${affectedSideText(p.affectedSide)}", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
        Spacer(Modifier.height(8.dp))
        if (p.linked) Pill("Linked to the app", tone = Tone.GOOD) else Pill("Not linked", tone = Tone.NEUTRAL)
        Spacer(Modifier.height(8.dp))
        Text("Last activity: ${activityLabel(overview.lastActivity, now, zone)}", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
    }
}

@Composable
private fun AttentionCard(
    overview: PatientOverview,
    zone: ZoneId,
    nav: PhysioNav,
    onReminder: (() -> Unit)?,
) {
    KCard(Modifier.fillMaxWidth(), highlight = overview.needsAttention) {
        SectionHeader("Needs attention")
        if (!overview.needsAttention) {
            Spacer(Modifier.height(4.dp))
            Text("Nothing needs your attention.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            return@KCard
        }
        for (plan in overview.pendingPlans) {
            LinkRow(
                title = "Plan version ${plan.version} to review",
                detail = Timestamps.parse(plan.createdAt)?.let { "Proposed ${formatDate(it, zone)}" } ?: "Waiting for your decision",
                actionLabel = "Review",
            ) { nav.toPlanReview(plan.id) }
        }
        for (a in overview.provisional) {
            val estimate = a.provisionalGrade?.let { "Provisional estimate $it" } ?: "No automatic estimate"
            LinkRow(
                title = "${movementLabel(a.movement)} (${sideLabel(a.side).lowercase()}) to confirm",
                detail = listOfNotNull(estimate, Timestamps.parse(a.assessedAt)?.let { formatDate(it, zone) }).joinToString(" · "),
                actionLabel = "Confirm",
            ) { nav.toConfirmGrade(a.clientId) }
        }
        for (g in overview.grades.filter { it.dropped }) {
            val latest = g.latestConfirmed
            val previous = g.previousConfirmed
            if (latest != null && previous != null) {
                InfoLine("${g.movement.label}: confirmed grade dropped from ${confirmedGradeText(previous)} to ${confirmedGradeText(latest)}.", Kin.Warn)
            }
        }
        if (PatientFlag.INACTIVE in overview.flags) {
            InfoLine(
                if (overview.lastActivity == null) "No activity recorded yet." else "No activity for ${overview.idleDays ?: INACTIVE_AFTER_DAYS} days.",
                Kin.Warn,
            )
            if (onReminder != null) QuietButton("Send a reminder", onReminder)
        }
        if (PatientFlag.NOT_LINKED in overview.flags) {
            InfoLine("Not linked to the app yet: create an invitation code under App access.", Kin.Muted)
        }
    }
}

/** A tappable row that opens another screen (≥ 48 dp tall). */
@Composable
private fun LinkRow(
    title: String,
    detail: String,
    actionLabel: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClickLabel = actionLabel, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
        }
        Spacer(Modifier.width(8.dp))
        Text(actionLabel, style = MaterialTheme.typography.labelLarge, color = Kin.Accent)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Kin.Accent)
    }
}

@Composable
private fun InfoLine(
    text: String,
    color: Color,
) {
    Text(text, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodyMedium, color = color)
}

// --------------------------------------------------------------------------- grades

/** What the physiotherapist last entered in the demonstration, with its date. Never an estimate. */
@Composable
private fun EnteredGradesCard(
    assessment: TherapistAssessment,
    zone: ZoneId,
) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Your latest grades")
        val date = Timestamps.parse(assessment.at)?.let { formatDate(it, zone) }.orEmpty()
        Text(
            "Entered by the physiotherapist · $date · ${assessment.affectedSide} side",
            style = MaterialTheme.typography.bodySmall,
            color = Kin.Muted,
        )
        for (movement in AssessedMovement.entries) {
            KeyValue(movement.label, assessment.grades[movement.key]?.let { "Grade $it" } ?: "Not assessed")
        }
    }
}

@Composable
private fun GradesCard(
    overview: PatientOverview,
    zone: ZoneId,
    nav: PhysioNav,
) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Grades", eyebrow = "MMT · ${affectedSideText(overview.patient.affectedSide)}")
        for (g in overview.grades) {
            Spacer(Modifier.height(12.dp))
            Text(g.movement.label, style = MaterialTheme.typography.titleMedium)
            ConfirmedGrade(g, zone)
            g.latestProvisional?.let { ProvisionalGrade(it.provisionalGrade, it.assessedAt, zone) { nav.toConfirmGrade(it.clientId) } }
        }
        GradeTrend(overview.grades, zone)
        Spacer(Modifier.height(8.dp))
        Caption("Automatic estimates are provisional (rule-based, not clinically validated). Only grades you confirm are clinical grades; the exercise level is derived from them.")
    }
}

@Composable
private fun ConfirmedGrade(
    grades: MovementGrades,
    zone: ZoneId,
) {
    val latest = grades.latestConfirmed
    val grade = latest?.clinicalGrade
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        GradeBadge(grade, Modifier.clearAndSetSemantics {}, label = latest?.let(::confirmedGradeText), size = 44)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Confirmed by physio", style = MaterialTheme.typography.labelMedium, color = Kin.Muted)
            if (latest == null || grade == null) {
                Text("No confirmed grade yet", style = MaterialTheme.typography.bodyMedium)
            } else {
                val date = Timestamps.parse(latest.assessedAt)?.let { " · ${formatDate(it, zone)}" }.orEmpty()
                val spoken = "Grade ${spokenGrade(grade, modifierOf(latest))} (${mmtTitle(grade)})$date"
                Text(
                    "Grade ${confirmedGradeText(latest)} (${mmtTitle(grade)})$date",
                    modifier = Modifier.semantics { contentDescription = spoken },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Exercise level ${exerciseLevel(grade)}", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                val previous = grades.previousConfirmed
                if (grades.dropped && previous != null) {
                    Text("Down from ${confirmedGradeText(previous)}", style = MaterialTheme.typography.bodySmall, color = Kin.Warn)
                }
            }
        }
    }
}

@Composable
private fun ProvisionalGrade(
    grade: Int?,
    assessedAt: String,
    zone: ZoneId,
    onConfirm: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClickLabel = "Confirm grade", role = Role.Button, onClick = onConfirm)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GradeBadge(grade, Modifier.clearAndSetSemantics {}, provisional = true, size = 44)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Provisional estimate", style = MaterialTheme.typography.labelMedium, color = Kin.Muted)
            val date = Timestamps.parse(assessedAt)?.let { " · ${formatDate(it, zone)}" }.orEmpty()
            Text((grade?.let { "Grade $it (${mmtTitle(it)})" } ?: "No automatic grade") + date, style = MaterialTheme.typography.bodyMedium)
            Text("Waiting for your confirmation", style = MaterialTheme.typography.bodySmall, color = Kin.Warn)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Kin.Accent)
    }
}

@Composable
private fun GradeTrend(
    grades: List<MovementGrades>,
    zone: ZoneId,
) {
    val colors = listOf(Kin.Accent, Kin.AxisZ)
    val series =
        grades.mapIndexedNotNull { i, g ->
            val points =
                g.confirmed.mapNotNull { a ->
                    val at = Timestamps.parse(a.assessedAt)
                    val grade = a.clinicalGrade
                    if (at == null || grade == null) null else ChartPoint(at.atZone(zone).toLocalDate().toEpochDay().toDouble(), grade.toDouble())
                }
            if (points.isEmpty()) null else Series(points, colors[i % colors.size], g.movement.label)
        }
    if (series.isEmpty()) return
    val xs = series.flatMap { s -> s.points.map { it.x } }
    val first = xs.min()
    val last = xs.max()
    val dayFormat = DateTimeFormatter.ofPattern("d MMM", LocalLocale.current.platformLocale)
    val label = { x: Double -> LocalDate.ofEpochDay(x.toLong()).format(dayFormat) }
    val description =
        "Confirmed grades over time. " +
            series.joinToString(" ") { s -> "${s.label}: " + s.points.sortedBy { it.x }.joinToString(", ") { "${it.y.toInt()} on ${label(it.x)}" } + "." }
    Spacer(Modifier.height(14.dp))
    Text("Confirmed grades over time", style = MaterialTheme.typography.labelLarge, color = Kin.Muted)
    Spacer(Modifier.height(6.dp))
    LineChart(
        series = series,
        yMin = 0.0,
        yMax = 5.0,
        description = description,
        xMin = first,
        xMax = if (last > first) last else first + 1.0,
        yTicks = (0..5).map { it.toDouble() },
        xLabels = if (last > first) listOf(first to label(first), last to label(last)) else listOf(first to label(first)),
        showLegend = true,
    )
}

// ---------------------------------------------------------------------------- plans

@Composable
private fun PlanCard(
    plans: List<PlanRow>,
    now: Instant,
    zone: ZoneId,
    patient: PatientRow,
    nav: PhysioNav,
    demo: Boolean,
) {
    val current = currentPlan(plans, now)
    val expired = if (current == null) lastExpiredPlan(plans, now) else null
    val others = plans.filter { it.id != current?.id }.sortedByDescending { it.version }
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Exercise plan", action = { SecondaryButton(if (demo) "Edit programme" else "New plan", { nav.toNewPlan(patient.id) }) })
        Spacer(Modifier.height(8.dp))
        when {
            current != null -> {
                CurrentPlan(current, now, zone) { nav.toPlanReview(current.id) }
            }

            expired != null -> {
                val end = Timestamps.parse(expired.validUntil)?.let { " on ${formatDate(it, zone)}" }.orEmpty()
                Banner("Version ${expired.version} expired$end. The patient cannot play until you approve a new plan.", tone = Tone.WARN)
            }

            else -> {
                Text("No approved plan. The patient cannot play exercises until you approve one.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            }
        }
        if (others.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("All plans", style = MaterialTheme.typography.labelLarge, color = Kin.Muted)
            for (plan in others) {
                val status = plan.effectiveStatus(now)
                val created = Timestamps.parse(plan.createdAt)?.let { "Proposed ${formatDate(it, zone)}" } ?: ""
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .clickable(onClickLabel = "Open plan version ${plan.version}", role = Role.Button) { nav.toPlanReview(plan.id) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Version ${plan.version}", style = MaterialTheme.typography.bodyLarge)
                        if (created.isNotEmpty()) Text(created, style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                    }
                    PlanStatusPill(status, plan.status)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Kin.Accent)
                }
            }
        }
    }
}

@Composable
private fun CurrentPlan(
    plan: PlanRow,
    now: Instant,
    zone: ZoneId,
    onOpen: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        PlanStatusPill(PlanStatus.APPROVED, plan.status)
        Spacer(Modifier.width(8.dp))
        Text("Version ${plan.version}", style = MaterialTheme.typography.titleSmall)
    }
    Spacer(Modifier.height(6.dp))
    val until = Timestamps.parse(plan.validUntil)
    Text(
        if (until == null) {
            "No end date"
        } else {
            val days = ChronoUnit.DAYS.between(now, until)
            "Valid until ${formatDate(until, zone)} (" + (if (days < 1) "ends within a day" else "$days days left") + ")"
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    Spacer(Modifier.height(6.dp))
    for (item in plan.items) {
        val details =
            listOfNotNull(
                "level ${item.exerciseLevel}".takeIf { item.exerciseLevel > 0 },
                assistanceLabel(item.assistanceMode).lowercase(),
                item.prescribedReps?.let { "$it reps" },
                "caregiver".takeIf { item.caregiverRequired },
            ).joinToString(" · ")
        Text("• ${exerciseTitle(item.exerciseKey)}: $details", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 2.dp))
    }
    QuietButton("Open plan", onOpen)
}

// ------------------------------------------------------------------------- activity

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActivityCard(
    activity: ActivityStats,
    now: Instant,
    zone: ZoneId,
) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Activity", eyebrow = "Game sessions")
        Spacer(Modifier.height(8.dp))
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            maxItemsInEachRow = 2,
        ) {
            StatTile("Last 7 days", activity.sessionsLast7Days.toString(), Modifier.weight(1f), caption = "sessions")
            StatTile("Last 14 days", activity.sessionsLast14Days.toString(), Modifier.weight(1f), caption = "sessions")
            val average = activity.averageScore14Days
            StatTile(
                "Average score",
                average?.let(::formatNumber) ?: "–",
                Modifier.weight(1f),
                unit = if (average != null) "%" else null,
                caption = "game score, last 14 days",
            )
        }
        Spacer(Modifier.height(10.dp))
        val last = activity.lastSession
        Text(
            if (last == null) {
                "No game sessions yet."
            } else {
                listOfNotNull(
                    "Last session: ${activityLabel(activity.lastSessionAt, now, zone)}",
                    last.gameName.ifBlank { exerciseTitle(last.exerciseKey) },
                    last.gameScore?.let { "score ${formatNumber(it)}%" },
                ).joinToString(" · ")
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        Caption("Live sessions only; simulator practice is not counted.")
    }
}

// -------------------------------------------------------------------------- actions

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionsCard(
    patient: PatientRow,
    nav: PhysioNav,
    onReminder: () -> Unit,
    onClinicGrade: () -> Unit,
) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Actions")
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SecondaryButton("Progress", { nav.toProgress(patient.id) })
            SecondaryButton("PDF report", { nav.toReport(patient.id) })
            SecondaryButton("Send reminder", onReminder, enabled = patient.linked)
            SecondaryButton("Add clinic grade", onClinicGrade)
        }
        if (!patient.linked) {
            Spacer(Modifier.height(8.dp))
            Caption("Reminders reach the patient once they have linked the app with an invitation code.")
        }
    }
}

@Composable
private fun ReminderDialog(
    deps: PhysioDeps,
    patient: PatientRow,
    onDismiss: () -> Unit,
    onSent: () -> Unit,
) {
    var text by rememberSaveable(patient.id) { mutableStateOf(defaultReminder(patient)) }
    val action = rememberActionRunner()
    val recipient = patient.userId
    AlertDialog(
        onDismissRequest = { if (!action.busy) onDismiss() },
        title = { Text("Send a reminder") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${displayName(patient.fullName)} sees it in Notifications in the Kinetism app.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
                LongTextField(text, { text = it }, "Message", REMINDER_MAX)
                Caption("Keep clinical details out of reminders.")
                action.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Kin.Error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = recipient != null && text.isNotBlank() && !action.busy,
                onClick = {
                    if (recipient != null) {
                        action.run {
                            deps.repository.sendReminder(recipient, patient.id, text.trim())
                            onSent()
                        }
                    }
                },
            ) { Text(if (action.busy) "Sending…" else "Send") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !action.busy) { Text("Cancel") } },
    )
}

@Composable
private fun ClinicGradeDialog(
    deps: PhysioDeps,
    patient: PatientRow,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    var movement by rememberSaveable { mutableStateOf(Movement.SHOULDER_ABDUCTION) }
    var side by rememberSaveable { mutableStateOf(patient.affectedSide?.let(Side::fromKey)) }
    var grade by rememberSaveable { mutableStateOf<Int?>(null) }
    var gradeModifier by rememberSaveable { mutableStateOf<GradeModifier?>(null) }
    var notes by rememberSaveable { mutableStateOf("") }
    // Kept across retries, so a half-finished save is completed rather than duplicated.
    val clientId = rememberSaveable(movement, side) { UUID.randomUUID().toString() }
    val action = rememberActionRunner()
    AlertDialog(
        onDismissRequest = { if (!action.busy) onDismiss() },
        title = { Text("Add clinic grade") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "A grade you tested in clinic. It is saved as confirmed by you, without sensor data.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Kin.Muted,
                )
                FieldLabel("Movement")
                ChoiceRow(
                    Movement.entries,
                    movement,
                    { if (it == Movement.SHOULDER_ABDUCTION) "Shoulder" else "Elbow" },
                    { movement = it },
                    description = { it.label },
                )
                FieldLabel("Side")
                ChoiceRow(Side.entries, side, { it.label }, { side = it })
                FieldLabel("Grade")
                GradePicker(
                    grade,
                    { g ->
                        grade = g
                        if (!allowsModifier(g)) gradeModifier = null
                    },
                    compact = true,
                )
                val g = grade
                if (g != null) {
                    Text("${mmtTitle(g)} · exercise level ${exerciseLevel(g)}", style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
                    if (allowsModifier(g)) {
                        FieldLabel("Modifier")
                        ModifierPicker(g, gradeModifier, { gradeModifier = it })
                    }
                }
                LongTextField(notes, { notes = it }, "Notes (optional)", NOTES_MAX, minLines = 2)
                action.error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Kin.Error) }
            }
        },
        confirmButton = {
            val g = grade
            val s = side
            TextButton(
                enabled = g != null && s != null && !action.busy,
                onClick = {
                    if (g != null && s != null) {
                        action.run {
                            val row = clinicAssessment(patient.id, s, movement, Instant.now(), clientId)
                            deps.repository.addClinicGrade(row, g, modifierKey(g, gradeModifier), notes.trim().ifEmpty { null })
                            onSaved("Clinic grade ${formatGrade(g, gradeModifier)} saved for ${movement.label.lowercase()} (${s.label.lowercase()}).")
                        }
                    }
                },
            ) { Text(if (action.busy) "Saving…" else "Save grade") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !action.busy) { Text("Cancel") } },
    )
}

// -------------------------------------------------------------------------- profile

@Composable
private fun ProfileCard(
    deps: PhysioDeps,
    patient: PatientRow,
    onSaved: () -> Unit,
) {
    var editing by rememberSaveable(patient.id) { mutableStateOf(false) }
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Profile", action = { if (!editing) QuietButton("Edit", { editing = true }) })
        Spacer(Modifier.height(6.dp))
        if (editing) {
            ProfileEditor(deps, patient, onClose = { editing = false }, onSaved = onSaved)
        } else {
            KeyValue("Affected side", sideLabel(patient.affectedSide))
            KeyValue("Bicep circumference", patient.bicepCm?.let { "${formatNumber(it)} cm" } ?: "Not entered")
            KeyValue("Forearm circumference", patient.forearmCm?.let { "${formatNumber(it)} cm" } ?: "Not entered")
            KeyValue("Arm length", patient.armLengthCm?.let { "${formatNumber(it)} cm" } ?: "Not entered")
            Text("Clinical notes", style = MaterialTheme.typography.labelLarge, color = Kin.Muted, modifier = Modifier.padding(top = 8.dp))
            Text(patient.clinicalNotes?.takeIf { it.isNotBlank() } ?: "None", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(6.dp))
            Caption("Arm measurements feed the arm model behind the force and torque estimates.")
        }
    }
}

@Composable
private fun ProfileEditor(
    deps: PhysioDeps,
    patient: PatientRow,
    onClose: () -> Unit,
    onSaved: () -> Unit,
) {
    val initial = remember(patient.id) { ProfileForm.of(patient) }
    var name by rememberSaveable(patient.id) { mutableStateOf(initial.fullName) }
    var side by rememberSaveable(patient.id) { mutableStateOf(initial.side) }
    var bicep by rememberSaveable(patient.id) { mutableStateOf(initial.bicep) }
    var forearm by rememberSaveable(patient.id) { mutableStateOf(initial.forearm) }
    var armLength by rememberSaveable(patient.id) { mutableStateOf(initial.armLength) }
    var notes by rememberSaveable(patient.id) { mutableStateOf(initial.notes) }
    val check = ProfileForm(name, side, bicep, forearm, armLength, notes).check(patient)
    val nameError = check.nameError
    val action = rememberActionRunner()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(NAME_MAX) },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Full name") },
            singleLine = true,
            isError = nameError != null,
            supportingText = if (nameError != null) ({ Text(nameError) }) else null,
        )
        FieldLabel("Affected side")
        ChoiceRow(Side.entries, side, { it.label }, { side = it })
        FieldLabel("Arm measurements")
        CmField(bicep, { bicep = it }, "Bicep circumference", isError = check.armError != null)
        CmField(forearm, { forearm = it }, "Forearm circumference", isError = check.armError != null)
        CmField(armLength, { armLength = it }, "Arm length", isError = check.armError != null)
        check.armError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Kin.Error) }
        check.keptNote?.let { Caption(it) }
        LongTextField(notes, { notes = it }, "Clinical notes", NOTES_MAX, error = check.notesError)
        action.error?.let { Banner(it, tone = Tone.ERROR) }
        PrimaryButton(
            "Save profile",
            onClick = {
                check.changes?.let { changes ->
                    action.run {
                        deps.repository.updatePatient(patient.id, changes)
                        onSaved()
                        onClose()
                    }
                }
            },
            enabled = check.changes != null,
            loading = action.busy,
        )
        QuietButton("Cancel", { if (!action.busy) onClose() }, Modifier.fillMaxWidth(), color = Kin.Muted)
    }
}

// -------------------------------------------------------------------------- invites

@Composable
private fun InviteCard(
    deps: PhysioDeps,
    patient: PatientRow,
    invites: List<InviteRow>,
    now: Instant,
    zone: ZoneId,
) {
    val repo = deps.repository
    val latest = remember(invites, patient.id) { latestInvite(invites, patient.id) }
    val status = latest?.let { inviteStatus(it, now) }
    val active = status == InviteStatus.ACTIVE
    val action = rememberActionRunner()
    // The code exists only here, once: never saved, logged or put in saved state.
    var code by remember { mutableStateOf<NewInvite?>(null) }
    var confirmRevoke by remember { mutableStateOf(false) }
    KCard(Modifier.fillMaxWidth(), highlight = !active) {
        SectionHeader("App access", eyebrow = "Not linked yet")
        Spacer(Modifier.height(6.dp))
        Text(inviteStatusText(latest, status, zone), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(10.dp))
        action.error?.let {
            Banner(it, tone = Tone.ERROR)
            Spacer(Modifier.height(8.dp))
        }
        PrimaryButton(
            if (active) "Replace invitation code" else "Create invitation code",
            onClick = { action.run { code = repo.createInvite(patient.id) } },
            loading = action.busy,
        )
        if (active) {
            Spacer(Modifier.height(8.dp))
            SecondaryButton("Revoke invitation", { confirmRevoke = true }, Modifier.fillMaxWidth(), enabled = !action.busy)
        }
        Spacer(Modifier.height(8.dp))
        Caption(
            if (active) {
                "A new code makes the old one stop working. Codes are shown only once, when they are made."
            } else {
                "The patient enters the code in their own Kinetism app to link it to this record. It is shown only once."
            },
        )
    }
    code?.let { invite -> InviteCodeDialog(invite, displayName(patient.fullName), zone) { code = null } }
    if (confirmRevoke) {
        AlertDialog(
            onDismissRequest = { confirmRevoke = false },
            title = { Text("Revoke the invitation?") },
            text = { Text("The code stops working at once. You can create a new one later.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = false
                    action.run { repo.revokeInvite(patient.id) }
                }) { Text("Revoke") }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = false }) { Text("Keep it") } },
        )
    }
}

/** Shows a fresh invitation code once. Only "Done" closes it, so it is not lost by a stray tap. */
@Composable
private fun InviteCodeDialog(
    invite: NewInvite,
    patientName: String,
    zone: ZoneId,
    onDone: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    val formatted = remember(invite) { InviteCodes.format(invite.code) }
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text("Invitation code") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Give this code to $patientName. It is shown only now.", style = MaterialTheme.typography.bodyMedium)
                Surface(color = Kin.Deep, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        formatted,
                        Modifier.padding(14.dp),
                        style = KinType.mono.copy(fontSize = 22.sp, letterSpacing = 1.sp),
                        color = Kin.Accent,
                    )
                }
                Text(inviteGuidance(invite.expiresAt, zone), style = MaterialTheme.typography.bodyMedium)
                Caption("Kinetism does not keep the code. If it is lost, create a new one.")
                SecondaryButton(
                    if (copied) "Copied" else "Copy code",
                    {
                        scope.launch {
                            copied = runCatching { clipboard.setClipEntry(ClipEntry(sensitiveClip(formatted))) }.isSuccess
                        }
                    },
                    Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text("Done") } },
    )
}

/** Clipboard data marked sensitive, so Android does not preview the code on screen. */
private fun sensitiveClip(text: String): ClipData = ClipData.newPlainText("Kinetism invitation code", text).apply {
    val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE"
    description.extras = PersistableBundle().apply { putBoolean(key, true) }
}

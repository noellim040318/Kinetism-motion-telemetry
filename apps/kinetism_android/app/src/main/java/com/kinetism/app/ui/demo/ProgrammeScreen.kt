package com.kinetism.app.ui.demo

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.demo.AssessedMovement
import com.kinetism.app.demo.CLINICIAN_GRADES
import com.kinetism.app.demo.Candidate
import com.kinetism.app.demo.DemoViewer
import com.kinetism.app.demo.Dose
import com.kinetism.app.demo.FunctionalTasks
import com.kinetism.app.demo.Goal
import com.kinetism.app.demo.Impairment
import com.kinetism.app.demo.TherapistAssessment
import com.kinetism.app.demo.UNRESOLVED_TERM
import com.kinetism.app.demo.recommend
import com.kinetism.app.ui.PhysioDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.app.ui.patient.exerciseTitle
import com.kinetism.app.ui.patient.modeLabel
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.model.GameLevel
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.launch
import java.time.Instant

private val ASSISTANCE = listOf("passive", "active_assisted", "active", "supervised_resistance")
private val SUPERVISION =
    listOf(
        Dose.SUPERVISED to "Physiotherapist present",
        Dose.CAREGIVER to "Caregiver present",
        Dose.INDEPENDENT to "On their own",
    )

/** The plan rows of the chosen doses. */
internal fun planItems(doses: List<Dose>): List<PlanItemRow> = doses.map {
    PlanItemRow(
        exerciseKey = it.exerciseKey,
        // The everyday activities have no level; the games keep their own.
        exerciseLevel = gameLevel(it.exerciseKey),
        assistanceMode = it.assistance,
        prescribedSets = it.sets,
        prescribedReps = it.reps,
        prescribedDurationS = it.holdS,
        caregiverRequired = it.assistance == "passive" || it.supervision == Dose.CAREGIVER,
        caregiverInstructions = if (it.assistance == "passive" || it.supervision == Dose.CAREGIVER) "Stay with the patient and follow the physiotherapist's instructions." else null,
    )
}

private fun gameLevel(key: String): Int = when (GameLevel.fromKey(key)) {
    null -> 0
    GameLevel.PNF_D1, GameLevel.PNF_D2, GameLevel.TABLETOP, GameLevel.SUPINE -> 2
    else -> 3
}

/** The dosing a plan item carries, for editing it again. */
private fun doseOf(
    item: PlanItemRow,
    kept: Dose?,
): Dose = kept ?: Dose(
    item.exerciseKey,
    sets = item.prescribedSets ?: 1,
    reps = item.prescribedReps ?: 5,
    holdS = item.prescribedDurationS ?: 3,
    assistance = item.assistanceMode,
    supervision = if (item.caregiverRequired) Dose.CAREGIVER else Dose.SUPERVISED,
)

/** Why the programme cannot be approved yet, or null. A technique that needs hands cannot be done alone. */
internal fun programmeProblem(doses: List<Dose>): String? {
    if (doses.isEmpty()) return "Select at least one exercise."
    val alone =
        doses.firstOrNull {
            val task = FunctionalTasks.byKey(it.exerciseKey)
            it.supervision == Dose.INDEPENDENT && task != null && (task.needsConfirmation || task.supervised)
        }
    return alone?.let { "${exerciseTitle(it.exerciseKey)} needs someone present: change its supervision." }
}

/** The physiotherapist's assessment, the suggestions that follow from it, and the programme. */
@Composable
fun ProgrammeScreen(
    deps: PhysioDeps,
    patientId: String,
    onBack: () -> Unit,
) {
    val viewer = remember { deps.container.demoViewer() }
    val patient by remember(patientId) { deps.repository.patient(patientId) }.collectAsStateWithLifecycle(initialValue = null)
    val row = patient
    if (viewer == null || !viewer.isLinkedPhysio(patientId) || row == null) {
        KScaffold(title = "Assessment", onBack = onBack) { EmptyState("Not available", "Only the linked demo physiotherapist can open this.") }
        return
    }
    Programme(deps, viewer, patientId, row.affectedSide ?: "right", onBack)
}

@Composable
private fun Programme(
    deps: PhysioDeps,
    viewer: DemoViewer,
    patientId: String,
    recordedSide: String,
    onBack: () -> Unit,
) {
    val records = deps.container.demoRecords
    val repo = deps.repository
    // Only the physiotherapist's own last entry is ever loaded back into the form.
    val previous = remember { records.assessments(viewer, patientId).lastOrNull() }
    val measured by remember(patientId) { repo.assessments(patientId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var side by remember { mutableStateOf(previous?.affectedSide ?: recordedSide) }
    var grades by remember { mutableStateOf(previous?.grades.orEmpty()) }
    var impairments by remember { mutableStateOf(previous?.impairments.orEmpty().mapNotNull { n -> Impairment.entries.firstOrNull { it.name == n } }.toSet()) }
    var goals by remember { mutableStateOf(previous?.goals.orEmpty().mapNotNull { n -> Goal.entries.firstOrNull { it.name == n } }.toSet()) }
    var notes by remember { mutableStateOf(previous?.notes.orEmpty()) }
    var candidates by remember { mutableStateOf<List<Candidate>?>(null) }
    var doses by remember { mutableStateOf(records.draft(viewer, patientId)) }
    var showAll by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun assessment() = TherapistAssessment(patientId, Instant.now().toString(), side, grades, impairments.map { it.name }, goals.map { it.name }, notes.trim())

    fun toggle(
        key: String,
        on: Boolean,
    ) {
        confirming = false
        message = null
        doses = if (on) doses + Dose(key) else doses.filterNot { it.exerciseKey == key }
    }

    val plans by remember(patientId) { repo.plans(patientId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val current = plans.filter { it.status == "approved" }.maxByOrNull { it.version }
    val requests = plans.filter { it.status == "pending" }

    fun edit(plan: PlanRow) {
        confirming = false
        message = null
        doses = plan.items.map { doseOf(it, records.dose(plan.id, it.exerciseKey)) }
    }

    KScaffold(title = "Assessment and programme", onBack = onBack) {
        if (current != null) {
            KCard(Modifier.fillMaxWidth()) {
                Text("Approved programme · version ${current.version}", style = MaterialTheme.typography.titleSmall)
                for (item in current.items) {
                    Text(
                        "• ${exerciseTitle(item.exerciseKey)}: ${item.prescribedSets ?: 1} × ${item.prescribedReps ?: 0} reps",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                QuietButton("Edit a copy", { edit(current) })
            }
        }
        for (request in requests) {
            KCard(Modifier.fillMaxWidth(), highlight = true) {
                Text("Requested by the patient, not approved", style = MaterialTheme.typography.titleSmall)
                for (item in request.items) Text("• ${exerciseTitle(item.exerciseKey)}", style = MaterialTheme.typography.bodyMedium)
                QuietButton("Use as a starting draft", { edit(request) })
            }
        }
        SectionHeader("Your MMT grades")
        KCard(Modifier.fillMaxWidth()) {
            Text("Affected side", style = MaterialTheme.typography.titleSmall)
            Chips(listOf("left", "right"), { it.replaceFirstChar(Char::uppercase) }, { it == side }) { side = it }
            for (movement in AssessedMovement.entries) {
                Spacer(Modifier.height(8.dp))
                Text(movement.label, style = MaterialTheme.typography.titleSmall)
                Chips(
                    listOf("") + CLINICIAN_GRADES,
                    { it.ifEmpty { "Not assessed" } },
                    { (grades[movement.key] ?: "") == it },
                    describe = { "${movement.label} grade ${it.ifEmpty { "not assessed" }}" },
                ) { grades = if (it.isEmpty()) grades - movement.key else grades + (movement.key to it) }
            }
        }
        if (measured.isNotEmpty()) {
            KCard(Modifier.fillMaxWidth()) {
                Text("Automatic estimates (provisional)", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Computed by the app and known to be unreliable for the elbow. They are not your assessment and are never copied into it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Kin.Muted,
                )
                for (a in measured.distinctBy { it.movement }) {
                    KeyValue(exerciseTitle(a.movement), a.provisionalGrade?.toString() ?: "None")
                }
                Text(
                    "Without forearm sensor data, elbow compensation cannot be assessed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Kin.Muted,
                )
            }
        }
        SectionHeader("Impairments")
        Chips(Impairment.entries, { it.label }, { it in impairments }) { impairments = if (it in impairments) impairments - it else impairments + it }
        SectionHeader("Rehabilitation objectives")
        Chips(Goal.entries, { it.label }, { it in goals }) { goals = if (it in goals) goals - it else goals + it }
        OutlinedTextField(notes, { notes = it.take(500) }, Modifier.fillMaxWidth(), label = { Text("Notes") })
        PrimaryButton("Save assessment and suggest exercises", {
            records.saveAssessment(viewer, assessment())
            candidates = recommend(grades, impairments, goals)
            message = "Assessment saved."
        })
        candidates?.let { list ->
            SectionHeader("Suggestions")
            Text("Simple matching rules on what you entered. Nothing is selected for you.", style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
            if (list.isEmpty()) Text("Nothing to suggest: choose an impairment, an objective or a grade.")
            for (c in list) {
                Pick(c.title, c.reasons.joinToString("\n"), doses.any { it.exerciseKey == c.exerciseKey }) { toggle(c.exerciseKey, it) }
            }
            Text(UNRESOLVED_TERM, style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
        }
        QuietButton(if (showAll) "Hide the full list" else "Add an exercise by hand", { showAll = !showAll })
        if (showAll) {
            for (key in FunctionalTasks.all.map { it.key } + (GameLevel.ALL + GameLevel.REACH + GameLevel.ACTIVE).map { it.key }) {
                Pick(exerciseTitle(key), "", doses.any { it.exerciseKey == key }) { toggle(key, it) }
            }
        }
        if (doses.isNotEmpty()) SectionHeader("Programme (${doses.size})")
        for (dose in doses) {
            DoseCard(dose, { toggle(dose.exerciseKey, false) }) { changed ->
                confirming = false
                message = null
                doses = doses.map { if (it.exerciseKey == changed.exerciseKey) changed else it }
            }
        }
        val problem = programmeProblem(doses)
        message?.let { Banner(it, tone = Tone.GOOD) }
        problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = Kin.Warn) }
        SecondaryButton("Save draft", {
            records.saveDraft(viewer, patientId, doses)
            message = "Draft saved. The patient cannot see it."
        }, Modifier.fillMaxWidth())
        PrimaryButton("Approve programme", { confirming = true }, enabled = problem == null && !busy, loading = busy)
        if (confirming) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text("Approve this programme?") },
                text = { Text("The patient will see these ${doses.size} exercises. This replaces any approved programme.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirming = false
                        busy = true
                        val chosen = doses
                        scope.launch {
                            message =
                                runCatching {
                                    val plan = repo.proposePlan(patientId, "Physiotherapist's programme", planItems(chosen))
                                    records.approved(viewer, patientId, repo.decidePlan(plan.id, "approved", null, null).id, chosen)
                                    // Earlier requests are answered by this programme; they stay in the history.
                                    for (other in requests) repo.decidePlan(other.id, "rejected", "Replaced by your physiotherapist's programme.", null)
                                    doses = emptyList()
                                    "Programme approved."
                                }.getOrElse { it.message ?: "The programme could not be approved." }
                            busy = false
                        }
                    }) { Text("Yes, approve") }
                },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun <T> Chips(
    options: List<T>,
    label: (T) -> String,
    selected: (T) -> Boolean,
    describe: ((T) -> String)? = null,
    onClick: (T) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (option in options) {
            val spoken = describe?.invoke(option)
            FilterChip(
                selected = selected(option),
                onClick = { onClick(option) },
                label = { Text(label(option)) },
                modifier = if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier,
            )
        }
    }
}

@Composable
private fun Pick(
    title: String,
    detail: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.width(8.dp))
        androidx.compose.foundation.layout.Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodySmall, color = Kin.Muted)
        }
    }
}

@Composable
private fun DoseCard(
    dose: Dose,
    onRemove: () -> Unit,
    onChange: (Dose) -> Unit,
) {
    val title = exerciseTitle(dose.exerciseKey)
    KCard(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Stepper("Sets", dose.sets, 1..5, 1, title) { onChange(dose.copy(sets = it)) }
        Stepper("Repetitions", dose.reps, 1..30, 1, title) { onChange(dose.copy(reps = it)) }
        Stepper("Hold (s)", dose.holdS, 1..30, 1, title) { onChange(dose.copy(holdS = it)) }
        Stepper("Rest (s)", dose.restS, 0..120, 5, title) { onChange(dose.copy(restS = it)) }
        Stepper("Times a week", dose.timesPerWeek, 1..14, 1, title) { onChange(dose.copy(timesPerWeek = it)) }
        Text("Assistance", style = MaterialTheme.typography.titleSmall)
        Chips(ASSISTANCE, ::modeLabel, { it == dose.assistance }) { onChange(dose.copy(assistance = it)) }
        Text("Supervision", style = MaterialTheme.typography.titleSmall)
        Chips(SUPERVISION, { it.second }, { it.first == dose.supervision }) { onChange(dose.copy(supervision = it.first)) }
        QuietButton("Remove", onRemove, color = Kin.Error)
    }
}

@Composable
private fun Stepper(
    label: String,
    value: Int,
    range: IntRange,
    step: Int,
    exercise: String,
    onChange: (Int) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("$label: $value", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        QuietButton("−", { onChange((value - step).coerceIn(range)) }, Modifier.semantics { contentDescription = "Less $label for $exercise" })
        QuietButton("+", { onChange((value + step).coerceIn(range)) }, Modifier.semantics { contentDescription = "More $label for $exercise" })
    }
}

package com.kinetism.app.ui.physio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.domain.clinical.GradeModifier
import com.kinetism.domain.clinical.formatGrade
import com.kinetism.domain.clinical.mmtTitle
import com.kinetism.domain.plans.PlanStatus
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.Tone
import com.kinetism.ui.icons.KinIcons
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A loaded value that may itself be null ("not found"), as opposed to "still loading". */
internal class Found<T>(
    val value: T,
)

/** Runs one physiotherapist action at a time and keeps its failure message for the screen. */
@Stable
internal class ActionRunner(
    private val scope: CoroutineScope,
) {
    var busy: Boolean by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)

    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = actionErrorMessage(e)
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun rememberActionRunner(): ActionRunner {
    val scope = rememberCoroutineScope()
    return remember(scope) { ActionRunner(scope) }
}

/** Pull-to-refresh and refresh buttons: one refresh at a time; the sync pill shows failures. */
@Stable
internal class Refresher(
    private val scope: CoroutineScope,
    private val repository: KinetismRepository,
) {
    var refreshing: Boolean by mutableStateOf(false)
        private set

    fun refresh() {
        if (refreshing) return
        refreshing = true
        scope.launch {
            try {
                repository.refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Reported through the repository's sync state.
            } finally {
                refreshing = false
            }
        }
    }
}

@Composable
internal fun rememberRefresher(repository: KinetismRepository): Refresher {
    val scope = rememberCoroutineScope()
    return remember(scope, repository) { Refresher(scope, repository) }
}

@Composable
internal fun LoadingRow(text: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(24.dp), color = Kin.Accent, strokeWidth = 2.5.dp)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
    }
}

@Composable
internal fun Caption(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
}

/** Six big MMT grade buttons: the chosen grade in ink, the others neutral with an ink-ramp edge. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GradePicker(
    selected: Int?,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (grade in 0..5) {
            GradeOption(grade, grade == selected, { onSelect(grade) }, compact)
        }
    }
}

@Composable
private fun GradeOption(
    grade: Int,
    selected: Boolean,
    onClick: () -> Unit,
    compact: Boolean,
) {
    // The ink ramp marks only the edge: low grades sit too close to the surface to carry a digit.
    val edge = Kin.gradeColor(grade)
    val shape = RoundedCornerShape(16.dp)
    val side = if (compact) 52.dp else 64.dp
    Column(
        Modifier
            .widthIn(min = side)
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(side)
                .background(if (selected) Kin.Ink else Kin.SurfaceHi, shape)
                .border(if (selected) 3.dp else 2.dp, if (selected) Kin.Text else edge, shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                grade.toString(),
                modifier = Modifier.semantics { contentDescription = "Grade $grade, ${mmtTitle(grade)}" },
                style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = if (selected) Kin.OnInk else Kin.Text,
            )
        }
        if (!compact) {
            Text(
                mmtTitle(grade),
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) Kin.Text else Kin.Muted,
            )
        }
    }
}

/** Minus / none / plus for grades 2 to 4, shown as the resulting grade ("3-", "3", "3+"). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModifierPicker(
    grade: Int,
    selected: GradeModifier?,
    onSelect: (GradeModifier?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = listOf(GradeModifier.MINUS, null, GradeModifier.PLUS)
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = selected == option,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Grade ${spokenGrade(grade, option)}" },
                label = { Text(formatGrade(grade, option)) },
            )
        }
    }
}

/** One choice out of a few short options (side, movement, level, approval days). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun <T> ChoiceRow(
    options: List<T>,
    selected: T?,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    description: ((T) -> String)? = null,
) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            SegmentedButton(
                selected = option == selected,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index, options.size),
                modifier =
                Modifier
                    .heightIn(min = 48.dp)
                    .then(if (description != null) Modifier.semantics { contentDescription = description(option) } else Modifier),
                label = { Text(label(option)) },
            )
        }
    }
}

@Composable
internal fun FieldLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = Kin.Muted)
}

/** A centimetre value; accepts digits with a dot or a comma. */
@Composable
internal fun CmField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onValueChange(text.filter { it.isDigit() || it == '.' || it == ',' }.take(6)) },
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        suffix = { Text("cm") },
        singleLine = true,
        isError = isError,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
    )
}

/** Multi-line text with a character limit and a counter. */
@Composable
internal fun LongTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    maxLength: Int,
    modifier: Modifier = Modifier,
    error: String? = null,
    minLines: Int = 3,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValueChange(it.take(maxLength)) },
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        minLines = minLines,
        isError = error != null,
        supportingText = { Text(error ?: "${value.length} / $maxLength") },
    )
}

/** Repetitions with − and + buttons and a typed value; an invalid entry reports 0. */
@Composable
internal fun RepsField(
    reps: Int,
    onChange: (Int) -> Unit,
    exercise: String,
    modifier: Modifier = Modifier,
) {
    var text by remember { mutableStateOf(reps.toString()) }
    LaunchedEffect(reps) {
        if (reps in REPS_RANGE && text.toIntOrNull() != reps) text = reps.toString()
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Repetitions", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        IconButton(
            onClick = { onChange((reps - 1).coerceIn(REPS_RANGE)) },
            enabled = reps > REPS_RANGE.first,
            modifier = Modifier.semantics { contentDescription = "Fewer repetitions of $exercise" },
        ) { Text("−", style = MaterialTheme.typography.headlineSmall) }
        OutlinedTextField(
            value = text,
            onValueChange = { typed ->
                text = typed.filter(Char::isDigit).take(2)
                onChange(text.toIntOrNull()?.takeIf { it in REPS_RANGE } ?: 0)
            },
            modifier = Modifier.width(88.dp).semantics { contentDescription = "Repetitions of $exercise" },
            singleLine = true,
            isError = text.toIntOrNull() !in REPS_RANGE,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        IconButton(
            onClick = { onChange((reps + 1).coerceIn(REPS_RANGE)) },
            enabled = reps < REPS_RANGE.last,
            modifier = Modifier.semantics { contentDescription = "More repetitions of $exercise" },
        ) { Text("+", style = MaterialTheme.typography.headlineSmall) }
    }
}

/** A labelled switch whose whole row is the touch target. */
@Composable
internal fun SwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    caption: String? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (caption != null) Caption(caption)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** Orange means the physiotherapist acts; grades to confirm are ink, like grades; never red (DESIGN.md). */
internal fun flagTone(flag: PatientFlag): Tone = when (flag) {
    PatientFlag.PLAN_TO_REVIEW, PatientFlag.GRADE_DROPPED, PatientFlag.INACTIVE -> Tone.WARN
    PatientFlag.GRADES_TO_CONFIRM -> Tone.INK
    PatientFlag.NOT_LINKED -> Tone.NEUTRAL
}

private fun flagIcon(flag: PatientFlag): ImageVector? = when (flag) {
    PatientFlag.GRADES_TO_CONFIRM -> KinIcons.Strength
    PatientFlag.NOT_LINKED -> KinIcons.Me
    else -> null
}

/** A patient's chips: why they need attention, or, when on track, on how many of the last 7 days they were active. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlagPills(
    overview: PatientOverview,
    modifier: Modifier = Modifier,
) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (flag in PatientFlag.entries) {
            if (flag in overview.flags) {
                val tone = flagTone(flag)
                Pill(flagLabel(flag, overview), tone = tone, icon = flagIcon(flag) ?: tone.icon)
            }
        }
        if (overview.onTrack) {
            Pill("${overview.activeDays7} of 7 days", tone = if (overview.activeDays7 > 0) Tone.GOOD else Tone.NEUTRAL)
        }
    }
}

internal fun planTone(status: PlanStatus?): Tone = when (status) {
    PlanStatus.APPROVED -> Tone.GOOD
    PlanStatus.PENDING, PlanStatus.CHANGES_REQUESTED -> Tone.WARN
    PlanStatus.REJECTED, PlanStatus.EXPIRED -> Tone.ERROR
    null -> Tone.NEUTRAL
}

@Composable
internal fun PlanStatusPill(
    status: PlanStatus?,
    raw: String,
    modifier: Modifier = Modifier,
) {
    Pill(planStatusLabel(status, raw), modifier = modifier, tone = planTone(status))
}

/** One exercise of a stored plan, read-only. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlanItemCard(item: PlanItemRow) {
    KCard(Modifier.fillMaxWidth()) {
        Text(exerciseTitle(item.exerciseKey), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.size(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (item.exerciseLevel > 0) Pill("Level ${item.exerciseLevel}", tone = Tone.INFO)
            Pill(assistanceLabel(item.assistanceMode), tone = Tone.NEUTRAL)
            if (item.caregiverRequired) Pill("Caregiver required", tone = Tone.WARN)
        }
        assistanceHelp(item.assistanceMode)?.let {
            Spacer(Modifier.size(6.dp))
            Caption(it)
        }
        Spacer(Modifier.size(6.dp))
        KeyValue("Repetitions", item.prescribedReps?.toString() ?: "Not set")
        item.prescribedSets?.let { KeyValue("Sets", it.toString()) }
        item.prescribedDurationS?.let { KeyValue("Duration", "$it s") }
        if (item.caregiverRequired) {
            Text("Caregiver instructions", style = MaterialTheme.typography.labelLarge, color = Kin.Muted, modifier = Modifier.padding(top = 6.dp))
            Text(item.caregiverInstructions?.takeIf { it.isNotBlank() } ?: "None given.", style = MaterialTheme.typography.bodyMedium)
        }
        item.resistanceNote?.takeIf { it.isNotBlank() }?.let {
            Text("Resistance (applied by the physiotherapist)", style = MaterialTheme.typography.labelLarge, color = Kin.Muted, modifier = Modifier.padding(top = 6.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

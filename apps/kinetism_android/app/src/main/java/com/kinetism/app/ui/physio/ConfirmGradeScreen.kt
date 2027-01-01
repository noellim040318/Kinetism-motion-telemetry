package com.kinetism.app.ui.physio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.ui.PhysioDeps
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.PatientRow
import com.kinetism.domain.clinical.GradeModifier
import com.kinetism.domain.clinical.allowsModifier
import com.kinetism.domain.clinical.exerciseLevel
import com.kinetism.domain.clinical.formatGrade
import com.kinetism.domain.clinical.mmtTitle
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.EmptyState
import com.kinetism.ui.components.GradeBadge
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.KeyValue
import com.kinetism.ui.components.Pill
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.SectionHeader
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.flow.map
import java.time.ZoneId

@Composable
fun ConfirmGradeScreen(
    deps: PhysioDeps,
    clientId: String,
    onBack: () -> Unit,
) {
    val repo = deps.repository
    val found by remember(repo, clientId) { repo.allAssessments().map { list -> Found(list.firstOrNull { it.clientId == clientId }) } }.collectAsStateWithLifecycle(initialValue = null)
    val assessment = found?.value
    if (assessment == null) {
        KScaffold(title = "Confirm grade", onBack = onBack) {
            if (found == null) {
                LoadingRow("Loading assessment…")
            } else {
                EmptyState("Assessment not found", "It is not on this phone yet. Refresh the patient list and try again.")
            }
        }
        return
    }
    ConfirmGrade(deps, assessment, onBack)
}

@Composable
private fun ConfirmGrade(
    deps: PhysioDeps,
    assessment: MmtAssessmentRow,
    onBack: () -> Unit,
) {
    val repo = deps.repository
    val patient by remember(repo, assessment.patientId) { repo.patient(assessment.patientId) }.collectAsStateWithLifecycle(initialValue = null)
    val measurements by remember(repo, assessment.patientId) { repo.measurements(assessment.patientId) }.collectAsStateWithLifecycle(initialValue = emptyList())
    val measurement = measurements.firstOrNull { it.clientId == assessment.clientId }
    val explanation = remember(assessment, measurement, patient) { explainProvisional(assessment, measurement, patient) }
    val zone = remember { ZoneId.systemDefault() }
    val keys = arrayOf<Any?>(assessment.clientId, assessment.status, assessment.clinicalGrade, assessment.clinicalModifier)
    var grade by rememberSaveable(*keys) {
        // In the demonstration the physiotherapist's grade is never filled from the automatic one.
        mutableStateOf(assessment.clinicalGrade ?: assessment.provisionalGrade.takeUnless { deps.isDemo })
    }
    var modifierKeyState by rememberSaveable(*keys) { mutableStateOf(assessment.clinicalModifier) }
    var notes by rememberSaveable(*keys) { mutableStateOf(assessment.clinicianNotes.orEmpty()) }
    var saved by remember { mutableStateOf<String?>(null) }
    val action = rememberActionRunner()
    val chosenModifier = modifierKeyState?.let(GradeModifier::fromKey)

    KScaffold(
        title = if (assessment.isConfirmed) "Confirmed grade" else "Confirm grade",
        subtitle = patient?.fullName,
        onBack = onBack,
    ) {
        AssessmentCard(assessment, patient, deps.userId, zone)
        MeasurementCard(measurement)
        ProvisionalCard(explanation)
        Banner(
            "Sensors cannot tell grade 0 from 1 (palpate for a trace contraction) or grade 4 from 5 (test with manual resistance). Only your grade becomes the clinical grade.",
            tone = Tone.INFO,
        )
        if (assessment.isConfirmed) ConfirmedCard(assessment, zone)

        KCard(Modifier.fillMaxWidth()) {
            SectionHeader(if (assessment.isConfirmed) "Override the grade" else "Your grade", eyebrow = "Clinical grade")
            Spacer(Modifier.height(10.dp))
            GradePicker(
                grade,
                { g ->
                    grade = g
                    if (!allowsModifier(g)) modifierKeyState = null
                },
            )
            val g = grade
            if (g != null) {
                Spacer(Modifier.height(10.dp))
                Text("${mmtTitle(g)} · exercise level ${exerciseLevel(g)} for plans", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
                if (allowsModifier(g)) {
                    Spacer(Modifier.height(10.dp))
                    FieldLabel("Modifier (grades 2 to 4 only)")
                    Spacer(Modifier.height(6.dp))
                    ModifierPicker(g, chosenModifier, { modifierKeyState = it?.key })
                }
            }
            Spacer(Modifier.height(12.dp))
            LongTextField(notes, { notes = it }, "Clinician notes (optional)", NOTES_MAX, minLines = 2)
        }

        action.error?.let { Banner(it, tone = Tone.ERROR) }
        saved?.let { Banner(it, tone = Tone.GOOD) }
        val g = grade
        PrimaryButton(
            when {
                g == null -> "Choose a grade"
                assessment.isConfirmed -> "Save override: grade ${formatGrade(g, chosenModifier)}"
                else -> "Confirm grade ${formatGrade(g, chosenModifier)}"
            },
            onClick = {
                if (g != null) {
                    val modifierToStore = modifierKey(g, chosenModifier)
                    action.run {
                        repo.confirmAssessment(assessment.clientId, g, modifierToStore, notes.trim().ifEmpty { null })
                        saved = "Saved: grade ${formatGrade(g, chosenModifier)} (${mmtTitle(g)}), exercise level ${exerciseLevel(g)}."
                    }
                }
            },
            enabled = g != null,
            loading = action.busy,
        )
        if (saved != null) SecondaryButton("Back", onBack, Modifier.fillMaxWidth())
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun AssessmentCard(
    assessment: MmtAssessmentRow,
    patient: PatientRow?,
    myUserId: String,
    zone: ZoneId,
) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader(movementLabel(assessment.movement), eyebrow = "Assessment")
        Spacer(Modifier.height(8.dp))
        KeyValue("Side", sideLabel(assessment.side))
        Timestamps.parse(assessment.assessedAt)?.let { KeyValue("Assessed", formatDateTime(it, zone)) }
        KeyValue("Test position", testPositionLabel(assessment.testPosition))
        val recorder =
            when (assessment.recordedBy) {
                null -> null
                myUserId -> "You"
                patient?.userId -> "The patient's app"
                else -> "Another account"
            }
        recorder?.let { KeyValue("Recorded by", it) }
    }
}

@Composable
private fun MeasurementCard(measurement: MeasurementRow?) {
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Measurement", eyebrow = "Sensors")
        Spacer(Modifier.height(8.dp))
        if (measurement == null) {
            Text("No sensor measurement is stored with this assessment.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
            return@KCard
        }
        if (measurement.dataSource == MeasurementRow.DATA_SOURCE_SIMULATOR) {
            Pill("Simulator data: not a real measurement", tone = Tone.WARN)
            Spacer(Modifier.height(8.dp))
        }
        KeyValue("Peak angle", measurement.peakAngleDeg?.let { "${formatNumber(it)}°" } ?: "Not recorded")
        measurement.romDeg?.let { KeyValue("Range of motion", "${formatNumber(it)}°") }
        measurement.durationS?.let { KeyValue("Duration", "${formatNumber(it)} s") }
        KeyValue("Sensor quality", humanise(measurement.sensorQuality))
        measurement.torqueEstimateNm?.let {
            KeyValue("Torque (estimate)", "${formatNumber(it)} N·m")
            Caption("Estimated from the angle and the arm's size (arm model), not measured.")
        }
    }
}

@Composable
private fun ProvisionalCard(explanation: GradeExplanation) {
    val stored = explanation.provisionalGrade
    val recomputed = explanation.recomputed
    if (stored == null && recomputed == null) {
        KCard(Modifier.fillMaxWidth()) {
            SectionHeader("No automatic estimate", eyebrow = "Automatic · rule-based")
            Spacer(Modifier.height(6.dp))
            Text("This assessment has no sensor estimate, for example a grade tested in clinic.", style = MaterialTheme.typography.bodyMedium, color = Kin.Muted)
        }
        return
    }
    KCard(Modifier.fillMaxWidth()) {
        SectionHeader("Provisional estimate", eyebrow = "Automatic · rule-based")
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            GradeBadge(stored, provisional = true)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stored?.let { "Grade $it (${mmtTitle(it)})" } ?: "No automatic grade", style = MaterialTheme.typography.titleMedium)
                Text("Not clinically validated: a suggestion for your review.", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
            }
        }
        Spacer(Modifier.height(10.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when {
                recomputed == null -> {
                    Text(
                        "No peak angle is stored, so the rule-based reasoning cannot be shown.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Kin.Muted,
                    )
                }

                explanation.differs -> {
                    Text(
                        "Recomputed from the stored peak angle the rules give grade ${recomputed.grade}; the original estimate also used posture details that are not stored.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Kin.Muted,
                    )
                    Text(recomputed.rationale, style = MaterialTheme.typography.bodyMedium)
                }

                else -> {
                    Text(recomputed.rationale, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (explanation.needsPhysioConfirmation) {
                Banner(
                    when {
                        stored == 0 || recomputed?.grade == 0 -> "Grade 0 or 1? Palpate for a trace contraction: the sensors cannot tell them apart."
                        else -> "Grade 4 or 5? Test with manual resistance: the sensors cannot measure it."
                    },
                    tone = Tone.WARN,
                )
            }
        }
    }
}

@Composable
private fun ConfirmedCard(
    assessment: MmtAssessmentRow,
    zone: ZoneId,
) {
    val grade = assessment.clinicalGrade ?: return
    KCard(Modifier.fillMaxWidth(), highlight = true) {
        SectionHeader("Confirmed by physio", eyebrow = "Clinical grade")
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            GradeBadge(grade, label = confirmedGradeText(assessment))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Grade ${confirmedGradeText(assessment)} (${mmtTitle(grade)})", style = MaterialTheme.typography.titleMedium)
                Timestamps.parse(assessment.confirmedAt)?.let {
                    Text("Confirmed ${formatDateTime(it, zone)}", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
                }
                Text("Exercise level ${assessment.exerciseLevel ?: exerciseLevel(grade)}", style = MaterialTheme.typography.bodySmall, color = Kin.Faint)
            }
        }
        assessment.clinicianNotes?.takeIf { it.isNotBlank() }?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

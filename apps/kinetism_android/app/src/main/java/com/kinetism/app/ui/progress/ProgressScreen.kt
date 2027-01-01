package com.kinetism.app.ui.progress

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kinetism.app.ui.common.KScaffold
import com.kinetism.data.model.PatientRow
import com.kinetism.data.repo.KinetismRepository
import com.kinetism.ui.components.LoadingBox
import com.kinetism.ui.components.SecondaryButton
import java.time.Instant
import java.time.ZoneId

/**
 * Progress on muscle (desktop `ui/progress.rs`). The patient sees a friendly summary; the
 * physiotherapist gets the clickable muscle map, the daily MMT grid, the trends, the
 * draft recovery guideline and the muscle summary. Both read the local cache only.
 */
@Composable
fun ProgressScreen(
    repository: KinetismRepository,
    patient: PatientRow,
    physioView: Boolean,
    onBack: (() -> Unit)?,
    onReport: () -> Unit,
    /** Demo only: the exercise outcome counts. */
    onOutcomes: (() -> Unit)? = null,
) {
    val assessments by remember(repository, patient.id) { repository.assessments(patient.id) }.collectAsStateWithLifecycle(initialValue = null)
    val measurements by remember(repository, patient.id) { repository.measurements(patient.id) }.collectAsStateWithLifecycle(initialValue = null)
    val games by remember(repository, patient.id) { repository.gameSessions(patient.id) }.collectAsStateWithLifecycle(initialValue = null)
    val zone = remember { ZoneId.systemDefault() }
    val model =
        remember(patient, assessments, measurements, games) {
            val a = assessments
            val m = measurements
            val g = games
            if (a == null || m == null || g == null) null else buildProgress(patient, a, m, g, Instant.now(), zone)
        }
    KScaffold(
        title = "Progress",
        subtitle = if (physioView) "${patient.fullName} · ${patient.patientCode}" else "${affectedSide(patient).label} arm",
        onBack = onBack,
        largeTitle = onBack == null,
    ) {
        onOutcomes?.let { SecondaryButton("Exercise outcomes", it, Modifier.fillMaxWidth()) }
        when {
            model == null -> LoadingBox(Modifier.height(240.dp), text = "Loading progress…")
            physioView -> PhysioProgress(model, onReport)
            else -> PatientProgress(model, onReport)
        }
    }
}

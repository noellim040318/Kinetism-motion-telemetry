package com.kinetism.app.ui

import com.kinetism.app.AppContainer
import com.kinetism.app.AppSession
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.ProfileRow
import com.kinetism.data.repo.KinetismRepository

/** Everything a patient-side screen needs. The patient record is always the signed-in person's own. */
class PatientDeps(
    val container: AppContainer,
    val session: AppSession,
    val repository: KinetismRepository,
    val userId: String,
    val patient: PatientRow,
) {
    val isDemo: Boolean get() = session.isDemo
}

/** Everything a physiotherapist-side screen needs. */
class PhysioDeps(
    val container: AppContainer,
    val session: AppSession,
    val repository: KinetismRepository,
    val userId: String,
    val profile: ProfileRow,
) {
    val isDemo: Boolean get() = session.isDemo
}

/** Navigation actions available to patient screens. */
class PatientNav(
    val toConnectSensor: () -> Unit,
    val toAssess: (movement: String) -> Unit,
    val toPlay: (planItemId: String) -> Unit,
    val toMassage: (massage: Int) -> Unit,
    val toPlans: () -> Unit,
    val toProgress: () -> Unit,
    val toOutcomes: () -> Unit,
    val toNotifications: () -> Unit,
    val toSettings: () -> Unit,
    val toReport: () -> Unit,
    val back: () -> Unit,
)

/** Navigation actions available to physiotherapist screens. */
class PhysioNav(
    val toPatient: (patientId: String) -> Unit,
    val toNewPatient: () -> Unit,
    val toConfirmGrade: (clientId: String) -> Unit,
    val toPlanReview: (planId: String) -> Unit,
    val toNewPlan: (patientId: String) -> Unit,
    val toProgramme: (patientId: String) -> Unit,
    val toOutcomes: (patientId: String) -> Unit,
    val toHistory: (patientId: String) -> Unit,
    val toProgress: (patientId: String) -> Unit,
    val toReport: (patientId: String) -> Unit,
    val toNotifications: () -> Unit,
    val toSettings: () -> Unit,
    val back: () -> Unit,
)

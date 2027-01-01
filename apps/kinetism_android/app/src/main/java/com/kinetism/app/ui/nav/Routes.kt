package com.kinetism.app.ui.nav

import kotlinx.serialization.Serializable

/*
 * Type-safe navigation routes. Patient and physiotherapist have separate graphs; the
 * root decides which one from the signed-in profile's role.
 */

// Patient (used with a caregiver)
@Serializable
data object PatientHomeRoute

@Serializable
data object ConnectSensorRoute

/** Calibrate (if needed) then measure [movement] (`shoulder_abduction` / `elbow_flexion`), or run the MMT test (`mmt_test`: both). */
@Serializable
data class AssessRoute(
    val movement: String,
)

/** Play one item of the approved plan. */
@Serializable
data class PlayRoute(
    val planItemId: String,
)

/** Today's [massage]th massage of the arm (1 = after the first exercise). */
@Serializable
data class MassageRoute(
    val massage: Int,
)

@Serializable
data object PlansRoute

@Serializable
data object ProgressRoute

@Serializable
data object NotificationsRoute

@Serializable
data object SettingsRoute

@Serializable
data class ReportRoute(
    val patientId: String,
)

// Physiotherapist
@Serializable
data object PhysioHomeRoute

@Serializable
data class PatientDetailRoute(
    val patientId: String,
)

@Serializable
data class ConfirmGradeRoute(
    val clientId: String,
)

@Serializable
data class PlanReviewRoute(
    val planId: String,
)

@Serializable
data class NewPlanRoute(
    val patientId: String,
)

// Demo only
@Serializable
data class ProgrammeRoute(
    val patientId: String,
)

@Serializable
data class HistoryRoute(
    val patientId: String,
)

@Serializable
data class OutcomesRoute(
    val patientId: String,
)

@Serializable
data class OutcomeSessionRoute(
    val patientId: String,
    val sessionId: String,
)

@Serializable
data class ReplayAtRoute(
    val patientId: String,
    val sessionId: String,
    val atMs: Long,
)

@Serializable
data class ReplayRoute(
    val patientId: String,
    val sessionId: String,
)

@Serializable
data object NewPatientRoute

@Serializable
data class PatientProgressRoute(
    val patientId: String,
)

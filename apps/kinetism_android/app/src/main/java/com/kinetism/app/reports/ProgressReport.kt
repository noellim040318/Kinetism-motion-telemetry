package com.kinetism.app.reports

import com.kinetism.app.ui.auth.DISCLAIMER
import com.kinetism.app.ui.progress.AssessedGrade
import com.kinetism.app.ui.progress.DatedGrade
import com.kinetism.app.ui.progress.GradeValue
import com.kinetism.app.ui.progress.MeasuredAngle
import com.kinetism.app.ui.progress.PlayedGame
import com.kinetism.app.ui.progress.affectedSide
import com.kinetism.app.ui.progress.longDate
import com.kinetism.app.ui.progress.parseAssessments
import com.kinetism.app.ui.progress.parseGames
import com.kinetism.app.ui.progress.parseMeasurements
import com.kinetism.app.ui.progress.shortDate
import com.kinetism.app.ui.progress.streakDays
import com.kinetism.data.backend.Timestamps
import com.kinetism.data.model.GameSessionRow
import com.kinetism.data.model.MeasurementRow
import com.kinetism.data.model.MmtAssessmentRow
import com.kinetism.data.model.PatientRow
import com.kinetism.data.model.PlanItemRow
import com.kinetism.data.model.PlanRow
import com.kinetism.domain.clinical.Movement
import com.kinetism.domain.clinical.Muscle
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.model.GameLevel
import com.kinetism.domain.plans.Plan
import com.kinetism.domain.plans.PlanStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/*
 * The data of a PDF progress report, assembled from the cached rows (pure, so it is
 * tested without Android). Confirmed grades and provisional estimates are separate
 * sections; clinical notes and invitation codes are never read into a report.
 */

enum class ReportRange(
    val label: String,
    val days: Int?,
) {
    LAST_30_DAYS("Last 30 days", 30),
    LAST_90_DAYS("Last 90 days", 90),
    ALL("All records", null),
}

/** Local dates covered by a report, both inclusive; [from] is null for "All records" without any. */
data class ReportPeriod(
    val range: ReportRange,
    val from: LocalDate?,
    val to: LocalDate,
) {
    val days: Int get() = from?.let { ChronoUnit.DAYS.between(it, to).toInt() + 1 } ?: 0

    operator fun contains(day: LocalDate): Boolean = from != null && !day.isBefore(from) && !day.isAfter(to)

    val label: String get() = if (from == null) "${range.label} · no records yet" else "${range.label} · ${longDate(from)} – ${longDate(to)}"
}

/** Latest clinician-confirmed grade of one movement and side, and how it moved over the period. */
data class ReportGrade(
    val movement: Movement,
    val side: Side?,
    val latest: DatedGrade,
    /** Earliest confirmed grade inside the period (the start of the change shown). */
    val firstInPeriod: DatedGrade?,
    val confirmedInPeriod: Int,
) {
    val muscles: List<Muscle> get() = movement.muscles

    val changeText: String
        get() =
            when {
                firstInPeriod == null -> "Not reassessed in this period"
                confirmedInPeriod == 1 -> "Confirmed once in this period"
                else -> "${firstInPeriod.value.label} → ${latest.value.label} ($confirmedInPeriod confirmed)"
            }
}

/** Automatic estimates newer than the latest confirmed grade: provisional, awaiting review. */
data class ReportEstimate(
    val movement: Movement,
    val side: Side?,
    val latest: DatedGrade,
    val attempts: Int,
)

data class AdherenceBar(
    val label: String,
    val from: LocalDate,
    val to: LocalDate,
    val sessions: Int,
)

data class GameSummary(
    val name: String,
    val sessions: Int,
    val averageScore: Double?,
    val bestScore: Double?,
)

data class Adherence(
    val sessions: Int,
    val activeDays: Int,
    val periodDays: Int,
    val sessionsPerWeek: Double,
    val averageScore: Double?,
    val bestScore: Double?,
    /** Days in a row with a game up to the report date (not limited to the period). */
    val currentStreak: Int,
    /** Bars per week rather than per day (periods longer than [DAILY_BARS_MAX_DAYS]). */
    val weekly: Boolean,
    val bars: List<AdherenceBar>,
    val games: List<GameSummary>,
    val simulatorSessions: Int,
)

data class ReportPlanItem(
    val title: String,
    val dose: String,
    val assistance: String,
    val caregiverRequired: Boolean,
)

data class ReportPlan(
    val version: Int,
    val approvedAt: Instant?,
    val validUntil: Instant?,
    val items: List<ReportPlanItem>,
)

data class ProgressReport(
    val patientName: String,
    val patientCode: String,
    val affectedSide: Side,
    val period: ReportPeriod,
    val generatedAt: Instant,
    val zone: ZoneId,
    /** Made in the demo: every page says so. */
    val demo: Boolean,
    val confirmedGrades: List<ReportGrade>,
    /** Muscles with no MMT test, with their game sessions in the period. */
    val gameTrainedMuscles: List<Pair<Muscle, Int>>,
    val pendingEstimates: List<ReportEstimate>,
    /** Every measurement of the period (both arms), oldest first. */
    val measurements: List<MeasuredAngle>,
    /** Peak angles of the affected arm in the period, per movement, oldest first. */
    val romTrend: Map<Movement, List<MeasuredAngle>>,
    val adherence: Adherence,
    val plan: ReportPlan?,
    val disclaimer: String = DISCLAIMER,
) {
    val generatedDay: LocalDate get() = generatedAt.atZone(zone).toLocalDate()

    val fileName: String get() = reportFileName(patientCode, generatedDay)

    val isEmpty: Boolean get() = confirmedGrades.isEmpty() && pendingEstimates.isEmpty() && measurements.isEmpty() && adherence.sessions == 0
}

/** Longest period drawn with one adherence bar per day. */
const val DAILY_BARS_MAX_DAYS: Int = 31

/** `kinetism-report-<patientCode>-<yyyyMMdd>.pdf`, with anything unsafe in a file name replaced. */
fun reportFileName(
    patientCode: String,
    day: LocalDate,
): String {
    val code =
        patientCode
            .trim()
            .map { c -> if ((c.isLetterOrDigit() && c.code < 128) || c == '-' || c == '_') c else '_' }
            .joinToString("")
            .ifEmpty { "patient" }
    return "kinetism-report-$code-${day.format(DateTimeFormatter.BASIC_ISO_DATE)}.pdf"
}

/**
 * Assembles the report of [patient] for [range] ending today (in [zone]). Rows of other
 * patients and rows dated after today are ignored.
 */
fun assembleReport(
    patient: PatientRow,
    assessments: List<MmtAssessmentRow>,
    measurements: List<MeasurementRow>,
    games: List<GameSessionRow>,
    plans: List<PlanRow>,
    range: ReportRange,
    now: Instant,
    zone: ZoneId,
    demo: Boolean = false,
): ProgressReport {
    val today = now.atZone(zone).toLocalDate()
    val side = affectedSide(patient)
    val assessed = parseAssessments(assessments.filter { it.patientId == patient.id }, zone).filter { !it.day.isAfter(today) }
    val measured = parseMeasurements(measurements.filter { it.patientId == patient.id }, zone).filter { !it.day.isAfter(today) }
    val played = parseGames(games.filter { it.patientId == patient.id }, zone).filter { !it.day.isAfter(today) }
    val from =
        when (val days = range.days) {
            null -> listOfNotNull(assessed.firstOrNull()?.day, measured.firstOrNull()?.day, played.firstOrNull()?.day).minByOrNull { it.toEpochDay() }
            else -> today.minusDays(days - 1L)
        }
    val period = ReportPeriod(range, from, today)
    val periodGames = played.filter { it.day in period }
    return ProgressReport(
        patientName = patient.fullName,
        patientCode = patient.patientCode,
        affectedSide = side,
        period = period,
        generatedAt = now,
        zone = zone,
        demo = demo,
        confirmedGrades = confirmedGrades(assessed, period, side),
        gameTrainedMuscles = Muscle.entries.filter { it.gradedBy() == null }.map { m -> m to periodGames.count { it.level?.muscles?.contains(m) == true } },
        pendingEstimates = pendingEstimates(assessed, period, side),
        measurements = measured.filter { it.day in period },
        romTrend =
        Movement.entries
            .associateWith { m -> measured.filter { it.movement == m && it.day in period && it.degrees != null && (it.side == null || it.side == side) } }
            .filterValues { it.isNotEmpty() },
        adherence = adherence(played, period),
        plan = currentPlan(plans.filter { it.patientId == patient.id }, now),
    )
}

private fun sideOrder(affected: Side): Comparator<Pair<Movement, Side?>> = compareBy({ it.second != affected }, { it.first.ordinal }, { it.second?.ordinal ?: Int.MAX_VALUE })

/** Latest confirmed grade per movement and side (affected side first), whenever it was given. */
internal fun confirmedGrades(
    assessed: List<AssessedGrade>,
    period: ReportPeriod,
    affected: Side,
): List<ReportGrade> = assessed
    .groupBy { it.movement to it.side }
    .toSortedMap(sideOrder(affected))
    .mapNotNull { (key, rows) ->
        val confirmed = rows.mapNotNull { a -> a.confirmed?.let { DatedGrade(it, a.at, a.day) } }
        val latest = confirmed.lastOrNull() ?: return@mapNotNull null
        val inPeriod = confirmed.filter { it.day in period }
        ReportGrade(key.first, key.second, latest, inPeriod.firstOrNull(), inPeriod.size)
    }

/** Unreviewed automatic estimates of the period that are newer than the latest confirmed grade. */
internal fun pendingEstimates(
    assessed: List<AssessedGrade>,
    period: ReportPeriod,
    affected: Side,
): List<ReportEstimate> = assessed
    .groupBy { it.movement to it.side }
    .toSortedMap(sideOrder(affected))
    .mapNotNull { (key, rows) ->
        val reviewedAt = rows.lastOrNull { it.reviewed }?.at
        val pending =
            rows.mapNotNull { a ->
                a.estimate
                    ?.takeIf { !a.reviewed && a.day in period && (reviewedAt == null || a.at.isAfter(reviewedAt)) }
                    ?.let { DatedGrade(GradeValue(it), a.at, a.day) }
            }
        pending.lastOrNull()?.let { ReportEstimate(key.first, key.second, it, pending.size) }
    }

internal fun adherence(
    played: List<PlayedGame>,
    period: ReportPeriod,
): Adherence {
    val inPeriod = played.filter { it.day in period }
    val scores = inPeriod.mapNotNull { it.score }
    val days = period.days
    val weekly = days > DAILY_BARS_MAX_DAYS
    return Adherence(
        sessions = inPeriod.size,
        activeDays = inPeriod.map { it.day }.distinct().size,
        periodDays = days,
        sessionsPerWeek = if (days > 0) inPeriod.size * 7.0 / days else 0.0,
        averageScore = scores.takeIf { it.isNotEmpty() }?.average(),
        bestScore = scores.maxOrNull(),
        currentStreak = streakDays(played.map { it.day }.toSet(), period.to),
        weekly = weekly,
        bars = adherenceBars(inPeriod, period, weekly),
        games =
        inPeriod
            .groupBy { it.name }
            .map { (name, list) ->
                val s = list.mapNotNull { it.score }
                GameSummary(name, list.size, s.takeIf { it.isNotEmpty() }?.average(), s.maxOrNull())
            }.sortedWith(compareByDescending<GameSummary> { it.sessions }.thenBy { it.name }),
        simulatorSessions = inPeriod.count { it.simulator },
    )
}

/** Sessions per day, or per 7-day block ending today for long periods; oldest first. */
internal fun adherenceBars(
    games: List<PlayedGame>,
    period: ReportPeriod,
    weekly: Boolean,
): List<AdherenceBar> {
    val from = period.from ?: return emptyList()
    val perDay = games.filter { it.day in period }.groupingBy { it.day }.eachCount()
    if (!weekly) {
        return (0 until period.days).map { i ->
            val day = from.plusDays(i.toLong())
            AdherenceBar(day.dayOfMonth.toString(), day, day, perDay[day] ?: 0)
        }
    }
    val blocks = (period.days + 6) / 7
    return (blocks - 1 downTo 0).map { k ->
        val end = period.to.minusDays(7L * k)
        val start = end.minusDays(6).let { if (it.isBefore(from)) from else it }
        AdherenceBar(shortDate(start), start, end, perDay.filterKeys { !it.isBefore(start) && !it.isAfter(end) }.values.sum())
    }
}

/** The approved, unexpired plan in force at [now] (domain `Plan.isPlayable`), if any. */
internal fun currentPlan(
    plans: List<PlanRow>,
    now: Instant,
): ReportPlan? {
    val plan = plans.filter { isInForce(it, now) }.maxByOrNull { it.version } ?: return null
    return ReportPlan(plan.version, Timestamps.parse(plan.decidedAt), Timestamps.parse(plan.validUntil), plan.items.map(::planItem))
}

internal fun isInForce(
    row: PlanRow,
    now: Instant,
): Boolean {
    val status = PlanStatus.fromKey(row.status) ?: return false
    return Plan(
        id = row.id,
        patientId = row.patientId,
        version = row.version,
        status = status,
        rationale = "",
        decisionNotes = "",
        decidedAt = Timestamps.parse(row.decidedAt),
        validUntil = Timestamps.parse(row.validUntil),
        createdAt = Timestamps.parse(row.createdAt),
        items = emptyList(),
    ).isPlayable(now)
}

internal fun planItem(item: PlanItemRow): ReportPlanItem = ReportPlanItem(
    title = com.kinetism.app.demo.FunctionalTasks.byKey(item.exerciseKey)?.title ?: GameLevel.fromKey(item.exerciseKey)?.title ?: item.exerciseKey,
    dose = dose(item),
    assistance = assistanceLabel(item.assistanceMode),
    caregiverRequired = item.caregiverRequired,
)

internal fun dose(item: PlanItemRow): String {
    val reps = item.prescribedReps?.let { r -> item.prescribedSets?.let { s -> "$s × $r reps" } ?: "$r reps" }
    val time = item.prescribedDurationS?.let { "$it s" }
    return listOfNotNull(reps, time).joinToString(", ").ifEmpty { "–" }
}

fun assistanceLabel(mode: String): String = when (mode) {
    "passive" -> "Passive (caregiver moves the arm)"
    "active_assisted" -> "Active-assisted"
    "active" -> "Active"
    "supervised_resistance" -> "Supervised resistance"
    else -> mode.replace('_', ' ')
}

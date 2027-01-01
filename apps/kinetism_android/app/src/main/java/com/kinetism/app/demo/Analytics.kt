package com.kinetism.app.demo

/*
 * The numbers of the progress screen. Sample recordings and recordings made on this phone are
 * never added together: the screen shows one of the two.
 */
data class Totals(
    val prescribed: Int = 0,
    val complete: Int = 0,
    val incomplete: Int = 0,
    val incorrect: Int = 0,
    val unassessable: Int = 0,
    val remaining: Int = 0,
) {
    val attempts: Int get() = complete + incomplete + incorrect + unassessable

    /** Complete among the attempts that could be judged; null when none could. */
    val completionPercent: Int?
        get() = (complete + incomplete + incorrect).takeIf { it > 0 }?.let { Math.round(100.0 * complete / it).toInt() }

    /** Prescribed repetitions done, retries not adding to it; null without a prescription. */
    val adherencePercent: Int?
        get() = prescribed.takeIf { it > 0 }?.let { Math.round(100.0 * (it - remaining) / it).toInt() }

    val unassessablePercent: Int?
        get() = attempts.takeIf { it > 0 }?.let { Math.round(100.0 * unassessable / it).toInt() }
}

fun totals(sessions: List<SessionEvaluation>): Totals = sessions.fold(Totals()) { t, s ->
    Totals(
        prescribed = t.prescribed + s.prescribed,
        complete = t.complete + s.complete,
        incomplete = t.incomplete + s.count(Outcome.INCOMPLETE),
        incorrect = t.incorrect + s.count(Outcome.INCORRECT),
        unassessable = t.unassessable + s.count(Outcome.UNASSESSABLE),
        remaining = t.remaining + s.remaining,
    )
}

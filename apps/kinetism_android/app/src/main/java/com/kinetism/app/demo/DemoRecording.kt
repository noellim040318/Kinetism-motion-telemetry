package com.kinetism.app.demo

import com.kinetism.app.ui.PatientDeps
import com.kinetism.app.ui.session.LiveArmState
import com.kinetism.domain.sensor.Source
import java.time.Instant

/** A session being recorded, timed on the monotonic clock. A full or failing disk ends it, never the exercise. */
class DemoRecording(
    private val recorder: SessionRecorder,
    private val clock: () -> Long = System::nanoTime,
    private val store: DemoSessionStore? = null,
    /** The approved programme revision the exercise came from. */
    private val planId: String? = null,
) {
    val header: SessionHeader get() = recorder.header

    /** Keeps the evaluation of this recording beside it. */
    fun evaluated(
        attempts: List<Attempt>,
        status: String,
        sets: Int,
        reps: Int,
    ) {
        val h = header
        runCatching {
            store?.saveEvaluation(
                SessionEvaluation(
                    sessionId = h.id,
                    patientId = h.patientId,
                    exerciseKey = h.exerciseKey,
                    title = h.title,
                    planId = planId,
                    planVersion = h.planVersion,
                    side = h.side,
                    startedAt = h.startedAt,
                    origin = SessionEvaluation.USER,
                    source = h.source,
                    sets = sets,
                    reps = reps,
                    status = status,
                    attempts = attempts,
                ),
            )
        }
    }

    private fun safely(block: () -> Unit) {
        runCatching(block).onFailure { runCatching(recorder::close) }
    }

    fun elapsedMs(): Long = recorder.millis(clock())

    fun pose(sample: PoseSample) = safely { recorder.sample(clock(), sample) }

    fun mark(
        kind: String,
        label: String = "",
    ) = safely { recorder.mark(clock(), kind, label) }

    fun finish(
        status: String,
        reps: Int,
        repsTarget: Int,
        scorePercent: Double? = null,
        summary: String = "",
    ) = safely { recorder.finish(clock(), status, reps, repsTarget, scorePercent, summary) }

    fun close() = safely(recorder::close)
}

/**
 * A new recording for the demo patient's own exercise, or null: outside the demo, for anyone
 * else, or with a real sensor the patient did not choose to keep.
 */
fun PatientDeps.startDemoRecording(
    exerciseKey: String,
    title: String,
    planVersion: Int?,
    live: LiveArmState,
    keepRealMovement: Boolean,
    planId: String? = null,
): DemoRecording? {
    val viewer = container.demoViewer() ?: return null
    if (!isDemo || !viewer.isThePatient(patient.id)) return null
    if (live.source != Source.SIMULATOR && !keepRealMovement) return null
    val header =
        SessionHeader(
            patientId = patient.id,
            exerciseKey = exerciseKey,
            title = title,
            movement = exerciseKey,
            planVersion = planVersion,
            side = live.side.key,
            source = if (live.source == Source.SIMULATOR) "simulator" else live.source.name.lowercase(),
            startedAt = Instant.now().toString(),
            headingMeasured = live.headingMeasured,
            rotationCalibrated = live.rotationCalibrated,
        )
    return runCatching { DemoRecording(container.demoSessions.begin(header, System.nanoTime()), store = container.demoSessions, planId = planId) }.getOrNull()
}

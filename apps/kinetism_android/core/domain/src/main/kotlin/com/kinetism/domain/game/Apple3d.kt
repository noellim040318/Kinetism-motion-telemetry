package com.kinetism.domain.game

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.math.Pt
import com.kinetism.domain.math.Vec3
import com.kinetism.domain.math.asU8
import com.kinetism.domain.math.fmin
import com.kinetism.domain.math.toRadians
import kotlin.math.cos
import kotlin.math.sin

/*
 * Level 0 in 3D: trace an apple outline that floats in front of the body (desktop
 * `game/apple3d.rs`).
 *
 * The outline lies in a plane that is tilted away from the body's frontal plane, so one side of
 * the apple is nearer to the patient than the other. The wrist must follow it in all three
 * directions: staying level with the outline on screen is not enough, the hand also has to be at
 * the right depth. Only segment orientations are measured, so the wrist position is chained from
 * the two segment directions (arm lengths, shoulder at the origin). The score counts how much of
 * the outline was followed and how closely; it says nothing about strength.
 */

private const val LOOKAHEAD = 6

/** The outline plane is turned this far about the vertical axis. */
private const val TILT_DEG = 30.0

data class Apple3dPath(
    val points: List<Vec3>,
    val radius: Double,
)

/**
 * The apple floats in front of the shoulder, a little toward the working side and a little
 * above it, at a size that suits the patient's range.
 */
fun apple3dPath(
    side: Side,
    maxAbductionDeg: Double?,
): Apple3dPath {
    val rom = (maxAbductionDeg ?: 100.0).coerceIn(30.0, 180.0)
    val radius = (0.10 + 0.10 * ((rom - 30.0) / 150.0)).coerceIn(0.10, 0.20)
    val center = Vec3(side.sign * 0.12, 0.62, 0.18)
    val tilt = TILT_DEG.toRadians()
    // Horizontal axis of the outline: mostly sideways, partly into the depth.
    val across = Vec3(side.sign * cos(tilt), sin(tilt), 0.0)
    val flat = applePath(Pt(0.0, 0.0), radius)
    val points = flat.points.map { p -> center + across.scale(p.x) + Vec3.Z.scale(p.y) }
    return Apple3dPath(points, radius)
}

private fun dist3(
    a: Vec3,
    b: Vec3,
): Double = (a - b).length()

class Apple3dTracer(
    val path: Apple3dPath,
) {
    var next: Int = 0
        private set
    var started: Boolean = false
        private set
    var done: Boolean = false
        private set

    /**
     * How near (arm lengths, in 3D) the wrist must be to a checkpoint. Wrist positions come from
     * orientations only, so the tolerance is wider than for a 2D screen trace.
     */
    val tolerance: Double = (path.radius * 0.6).coerceIn(0.08, 0.11)
    var elapsed: Double = 0.0
        private set
    private var onPath = 0.0
    private var tracedTime = 0.0
    private var milestone = 0

    /** Set by [interrupt] until the hand is back at the next checkpoint. */
    private var rejoining = false

    /**
     * Tracking was lost: the checkpoints the hand may have passed unseen are not credited, so
     * progress goes on only from the next one.
     */
    fun interrupt() {
        rejoining = started
    }

    fun startPoint(): Vec3 = path.points[0]

    /** Where the hand should be now: the start circle, then the next checkpoint. */
    fun goal(): Vec3 = if (started) path.points[minOf(next, path.points.size - 1)] else startPoint()

    fun coverage(): Double = next.toDouble() / path.points.size.toDouble()

    /** Share of tracing time spent on the outline. */
    fun accuracy(): Double = if (tracedTime <= 0.0) {
        if (done) 1.0 else 0.0
    } else {
        (onPath / tracedTime).coerceIn(0.0, 1.0)
    }

    /** 0..1 score: coverage, accuracy and a gentle time component. */
    fun score(): Double {
        val time =
            if (elapsed <= 30.0) {
                1.0
            } else {
                (1.0 - (elapsed - 30.0) / 120.0).coerceIn(0.5, 1.0)
            }
        return 0.55 * coverage() + 0.30 * accuracy() + 0.15 * time * coverage()
    }

    fun update(
        hand: Vec3,
        dt: Double,
    ): List<TraceEvent> {
        val events = mutableListOf<TraceEvent>()
        if (done) return events
        if (!started) {
            if (dist3(hand, startPoint()) <= tolerance * 1.6) {
                started = true
                next = 1
                events.add(TraceEvent.Started)
            }
            return events
        }
        elapsed += dt
        tracedTime += dt
        val n = path.points.size
        val windowStart = maxOf(next - 3, 0)
        val windowEnd = minOf(next + 3, n - 1)
        val nearest = (windowStart..windowEnd).fold(Double.POSITIVE_INFINITY) { m, i -> fmin(m, dist3(hand, path.points[i])) }
        if (nearest <= tolerance) {
            onPath += dt
        }
        val last = if (rejoining) next else minOf(next + LOOKAHEAD, n - 1)
        val reached = (next..last).reversed().firstOrNull { dist3(hand, path.points[it]) <= tolerance }
        if (reached != null) {
            next = reached + 1
            rejoining = false
        }
        val percent = (coverage() * 100.0).asU8()
        for (m in intArrayOf(25, 50, 75)) {
            if (percent >= m && milestone < m) {
                milestone = m
                events.add(TraceEvent.Milestone(m))
            }
        }
        if (next >= n) {
            done = true
            events.add(TraceEvent.Completed)
        }
        return events
    }

    /** An independent copy of this tracer (Rust `Clone`). */
    fun deepCopy(): Apple3dTracer {
        val c = Apple3dTracer(path)
        c.next = next
        c.started = started
        c.done = done
        c.elapsed = elapsed
        c.onPath = onPath
        c.tracedTime = tracedTime
        c.milestone = milestone
        c.rejoining = rejoining
        return c
    }
}

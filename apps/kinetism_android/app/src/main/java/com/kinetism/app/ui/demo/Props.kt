package com.kinetism.app.ui.demo

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.kinetism.app.demo.Prop
import com.kinetism.app.ui.games.Projector
import com.kinetism.domain.math.Vec3

/* The everyday objects, drawn as simple solids at a place in the scene. Hard-coded colours: 3D scene only. */

private val WOOD = Color(0xFF9A6B43)
private val METAL = Color(0xFFB8C4CC)
private val WHITE_OBJECT = Color(0xFFF1F4F5)
private val CARD = Color(0xFFC9A26B)
private val BLUE = Color(0xFF5DA9E9)
private val AMBER = Color(0xFFFFC857)
private val TARGET_IDLE = Color(0xCCFFFFFF)
private val TARGET_DONE = Color(0xFF57DBC4)

private fun DrawScope.segment(
    p: Projector,
    a: Vec3,
    b: Vec3,
    width: Double,
    color: Color,
) {
    if (!p.project(a)) return
    val x = p.x
    val y = p.y
    val scale = p.scale
    if (!p.project(b)) return
    drawLine(color, Offset(x, y), Offset(p.x, p.y), strokeWidth = (width * scale).toFloat().coerceAtLeast(2f), cap = StrokeCap.Round)
}

private fun DrawScope.ball(
    p: Projector,
    at: Vec3,
    radius: Double,
    color: Color,
) {
    if (p.project(at)) drawCircle(color, (radius * p.scale).toFloat(), Offset(p.x, p.y))
}

/** The wrist target: a ring that fills as the position is held. */
fun DrawScope.drawTarget(
    p: Projector,
    at: Vec3,
    radius: Double,
    held: Float,
) {
    if (!p.project(at)) return
    val r = (radius * p.scale).toFloat()
    drawCircle(if (held > 0f) TARGET_DONE else TARGET_IDLE, r, Offset(p.x, p.y), style = Stroke(r * 0.12f))
    if (held > 0f) {
        drawArc(TARGET_DONE, -90f, 360f * held.coerceAtMost(1f), false, Offset(p.x - r * 0.75f, p.y - r * 0.75f), Size(r * 1.5f, r * 1.5f), style = Stroke(r * 0.25f))
    }
}

/** [at] is the object's place: at the hand while it is carried. [progress] 0..1 opens what opens. */
fun DrawScope.drawProp(
    p: Projector,
    prop: Prop,
    at: Vec3,
    progress: Float,
) {
    fun v(
        x: Double,
        y: Double,
        z: Double,
    ) = at + Vec3(x, y, z)
    when (prop) {
        Prop.CUP, Prop.SPOON -> {
            if (prop == Prop.CUP) {
                segment(p, v(0.0, 0.06, -0.06), v(0.0, 0.06, 0.08), 0.11, WHITE_OBJECT)
                segment(p, v(0.0, 0.06, 0.08), v(0.0, 0.06, 0.085), 0.08, BLUE)
                segment(p, v(0.06, 0.06, 0.04), v(0.06, 0.06, -0.03), 0.025, WHITE_OBJECT)
            } else {
                segment(p, v(0.0, 0.0, 0.0), v(0.0, 0.16, 0.02), 0.022, METAL)
                ball(p, v(0.0, 0.18, 0.02), 0.035, METAL)
            }
        }

        Prop.DRAWER -> {
            segment(p, v(-0.2, 0.08, 0.0), v(0.2, 0.08, 0.0), 0.16, WOOD)
            segment(p, v(-0.05, 0.02, 0.0), v(0.05, 0.02, 0.0), 0.035, METAL)
        }

        Prop.PARCEL -> {
            segment(p, v(-0.08, 0.06, 0.0), v(0.08, 0.06, 0.0), 0.16, CARD)
            segment(p, v(0.0, 0.06, -0.08), v(0.0, 0.06, 0.08), 0.02, WOOD)
        }

        Prop.CLOTH -> {
            segment(p, v(-0.07, 0.05, 0.0), v(0.07, 0.05, 0.0), 0.11, AMBER)
        }

        Prop.DIAL -> {
            ball(p, v(0.0, 0.08, 0.0), 0.09, METAL)
            segment(p, v(0.0, 0.06, 0.0), v(0.06 * progress, 0.06, 0.07), 0.02, BLUE)
        }

        Prop.IRON -> {
            segment(p, v(-0.09, 0.0, -0.07), v(0.09, 0.0, -0.07), 0.08, METAL)
            segment(p, v(-0.06, 0.0, 0.02), v(0.06, 0.0, 0.02), 0.035, BLUE)
        }

        Prop.TRAY -> {
            segment(p, v(-0.22, 0.08, 0.0), v(0.22, 0.08, 0.0), 0.045, WOOD)
            segment(p, v(0.08, 0.08, 0.03), v(0.08, 0.08, 0.13), 0.07, WHITE_OBJECT)
        }

        Prop.LANTERN -> {
            segment(p, v(0.0, 0.04, -0.04), v(0.0, 0.04, -0.16), 0.11, AMBER)
            segment(p, v(0.0, 0.04, 0.0), v(0.0, 0.04, -0.04), 0.025, METAL)
        }

        Prop.BLIND -> {
            val bottom = 0.45 - 0.35 * progress
            segment(p, v(0.0, 0.12, 0.0), v(0.0, 0.12, 0.55), 0.015, METAL)
            for (i in 0..3) {
                val z = bottom + i * 0.07
                segment(p, v(-0.3, 0.18, z), v(0.3, 0.18, z), 0.04, WHITE_OBJECT)
            }
        }

        Prop.BALL -> ball(p, v(0.0, 0.06, 0.0), 0.08, BLUE)
    }
}

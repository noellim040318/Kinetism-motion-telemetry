package com.kinetism.app.ui.games

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.kinetism.domain.clinical.Side
import com.kinetism.domain.game.Apple3dRound
import com.kinetism.domain.game.FruitKind
import com.kinetism.domain.game.Mode
import com.kinetism.domain.game.ReachRound
import com.kinetism.domain.game.pnf3d.Phase
import com.kinetism.domain.game.pnf3d.Round3d
import com.kinetism.domain.game.pnf3d.ZONE_ENTER
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.math.Vec3
import com.kinetism.ui.theme.Palettes
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * The 3D scene of the games (desktop `ui/lab3d.rs`: `paint_scene`, `draw_floor_and_body`,
 * `draw_faces`, `draw_arm`, `draw_round` and the reach / apple canvases), drawn on a Compose
 * canvas through the domain OrbitCamera. Per frame it reuses its paths, strokes, text layouts and
 * face buffers: only a few small objects are allocated.
 */

const val FLOOR_Z: Double = -1.73

/** The game is always drawn on black (DESIGN.md), whatever the app's appearance. */
private val GAME = Palettes.Dark

/** The 3D scene's background (DESIGN.md `scene`), also behind the exercise screen's picture. */
internal val SCENE_BACKGROUND = Color(0xFF0E181E)
private val GRID = Color.White.copy(alpha = 22f / 255f)
private val DROP_LINE = Color.White.copy(alpha = 28f / 255f)
private val SHADOW = Color.Black.copy(alpha = 80f / 255f)
private val GOLD = Color(0xFFFFD54F)
private val BLADE_GLOW = Color(0xFF9FE8FF)
private val ZONE_IDLE = Color.White.copy(alpha = 110f / 255f)
private val GUIDE = Color.White.copy(alpha = 120f / 255f)
private val ARROW = Color.White.copy(alpha = 170f / 255f)
private val APPLE_OUTLINE = Color(214, 40, 40)
private val FRUIT_RIM = Color.Black.copy(alpha = 110f / 255f)
private val HIGHLIGHT = Color.White.copy(alpha = 90f / 255f)
private val STEM = Color(0xFF5D3A1A)
private val LEAF = Color(0xFF4CAF50)

/** Fruit colours of the 3D game (desktop `fruit_colour`). */
fun fruitColor(kind: FruitKind): Color = when (kind) {
    FruitKind.APPLE -> Color(0xFFE53935)
    FruitKind.ORANGE -> Color(0xFFFB8C00)
    FruitKind.WATERMELON -> Color(0xFF43A047)
    FruitKind.LEMON -> Color(0xFFFDD835)
    FruitKind.PLUM -> Color(0xFF8E24AA)
}

private fun shade(
    c: Color,
    k: Float,
): Color = Color((c.red * k).coerceIn(0f, 1f), (c.green * k).coerceIn(0f, 1f), (c.blue * k).coerceIn(0f, 1f), c.alpha)

private fun lighten(
    c: Color,
    k: Float,
): Color = Color(c.red + (1f - c.red) * k, c.green + (1f - c.green) * k, c.blue + (1f - c.blue) * k, c.alpha)

class GameRenderer(
    private val measurer: TextMeasurer,
    private val dp: Float,
) {
    private val path = Path()
    private val poly = Path()
    private val stroke2 = Stroke(2f * dp, cap = StrokeCap.Round, join = StrokeJoin.Round)
    private val stroke3 = Stroke(3f * dp, cap = StrokeCap.Round, join = StrokeJoin.Round)
    private val stroke4 = Stroke(4f * dp, cap = StrokeCap.Round)
    private val stroke5 = Stroke(5f * dp, cap = StrokeCap.Round, join = StrokeJoin.Round)
    private val rimStroke = Stroke(1.5f * dp)
    private val guideStroke = Stroke(2.5f * dp, pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f * dp, 8f * dp)))
    private val labelStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    private val startLabel = measurer.measure("Start", labelStyle)
    private val targetLabel = measurer.measure("Target", labelStyle)
    private val appleStartLabel = measurer.measure("START", labelStyle.copy(fontSize = 18.sp))
    private val calibrateNotice = measurer.measure("Calibrate the arm to see it in 3D", TextStyle(fontSize = 16.sp, color = GAME.muted))
    private val numberStyle = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Bold)
    private val numberLabels = arrayOfNulls<TextLayoutResult>(8)
    private val popupStyle = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold)
    private val bigPopupStyle = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.ExtraBold)
    private val fruitGradients = FruitKind.entries.associateWith { listOf(lighten(fruitColor(it), 0.45f), fruitColor(it), shade(fruitColor(it), 0.55f)) }

    // Painter's algorithm buffers: screen polygons, their colours and depth sort keys.
    private var capacity = 0
    private var screen = FloatArray(0)
    private var counts = IntArray(0)
    private var faceColors = IntArray(0)
    private var keys = LongArray(0)
    private val sx = FloatArray(4)
    private val sy = FloatArray(4)
    private val qx = FloatArray(4)
    private val qy = FloatArray(4)

    // The guide path of the current round, in body coordinates (it never changes during a round).
    private var guideFor: Round3d? = null
    private val guide = DoubleArray(41 * 3)
    private val arrows = DoubleArray(3 * 6)

    fun draw(
        scope: DrawScope,
        session: PlaySession,
    ) = with(scope) {
        drawRect(SCENE_BACKGROUND)
        val p = session.projector
        p.setup(session.camera, size.width, size.height)
        val spec = session.spec ?: return@with
        floor(p)
        when (val mode = session.game?.mode) {
            is Mode.Pnf3d -> drawRound(p, mode.round)
            is Mode.Reach -> drawReach(p, mode.round, session.time)
            is Mode.Apple3d -> drawApple(p, mode.round, session.time)
            else -> Unit
        }
        drawTrail(p, session.trail)
        val sk = session.shown
        if (sk != null) {
            // An unmeasured forearm is not drawn: the HUD says why.
            if (sk.forearmMeasured) {
                dropShadow(p, sk.wrist, 0.06)
                dropShadow(p, sk.bladeTip, 0.04)
            }
            val alpha = if (session.live?.hasFreshData == true) 1f else 0.4f
            drawFigure(p, session.mesh, sk, spec.side, alpha)
            if (sk.forearmMeasured) drawBlade(p, sk, alpha)
        } else {
            drawFigure(p, session.mesh, null, spec.side, 1f)
            centered(calibrateNotice, size.width / 2f, size.height / 2f)
        }
        drawEffects(p, session.effects)
    }

    private fun DrawScope.centered(
        text: TextLayoutResult,
        x: Float,
        y: Float,
        color: Color = Color.Unspecified,
        alpha: Float = 1f,
    ) {
        val topLeft = Offset(x - text.size.width / 2f, y - text.size.height / 2f)
        drawText(text, color = Color.Black, topLeft = topLeft + Offset(1.5f * dp, 1.5f * dp), alpha = 0.6f * alpha)
        drawText(text, color = color, topLeft = topLeft, alpha = alpha)
    }

    /** A body-frame segment with depth-scaled width and distance fade (desktop `Scene::line`). */
    private fun DrawScope.line3(
        p: Projector,
        ax: Double,
        ay: Double,
        az: Double,
        bx: Double,
        by: Double,
        bz: Double,
        width: Float,
        color: Color,
    ) {
        if (!p.project(ax, ay, az)) return
        val x0 = p.x
        val y0 = p.y
        val s0 = p.scale
        val d0 = p.depth
        if (!p.project(bx, by, bz)) return
        val fade = p.fade((d0 + p.depth) * 0.5)
        val w = (width * (s0 + p.scale) * 0.5f / 220f).coerceIn(1f, 40f * dp)
        drawLine(color.copy(alpha = color.alpha * fade), Offset(x0, y0), Offset(p.x, p.y), strokeWidth = w, cap = StrokeCap.Round)
    }

    private fun DrawScope.line3(
        p: Projector,
        a: Vec3,
        b: Vec3,
        width: Float,
        color: Color,
    ) = line3(p, a.x, a.y, a.z, b.x, b.y, b.z, width, color)

    /** Faint drop line and shadow on the floor: the main depth cue (desktop `drop_shadow`). */
    private fun DrawScope.dropShadow(
        p: Projector,
        at: Vec3,
        radius: Double,
    ) {
        line3(p, at.x, at.y, at.z, at.x, at.y, FLOOR_Z, 2f, DROP_LINE)
        if (p.project(at.x, at.y, FLOOR_Z)) {
            val r = radius.toFloat() * p.scale
            drawOval(SHADOW, topLeft = Offset(p.x - r, p.y - r * 0.4f), size = Size(2f * r, 0.8f * r))
        }
    }

    /** The floor, the body and, when there is a pose, the measured arm (faded while it is stale). */
    internal fun DrawScope.figure(
        p: Projector,
        mesh: ArmMesh,
        sk: ArmSkeleton?,
        side: Side,
        alpha: Float,
    ) {
        floor(p)
        drawFigure(p, mesh, sk, side, alpha)
    }

    private fun DrawScope.drawFigure(
        p: Projector,
        mesh: ArmMesh,
        sk: ArmSkeleton?,
        side: Side,
        alpha: Float,
    ) {
        if (sk != null) mesh.build(sk) else mesh.clear()
        val armFaces = mesh.size
        drawArm(p, mesh.appendBody(side), alpha, armFaces)
    }

    private fun DrawScope.floor(p: Projector) {
        for (i in -4..4) {
            val v = i * 0.5
            line3(p, v, -2.0, FLOOR_Z, v, 2.0, FLOOR_Z, 2f, GRID)
            line3(p, -2.0, v, FLOOR_Z, 2.0, v, FLOOR_Z, 2f, GRID)
        }
    }

    private fun ensureCapacity(n: Int) {
        if (n <= capacity) return
        capacity = n
        screen = FloatArray(n * 8)
        counts = IntArray(n)
        faceColors = IntArray(n)
        keys = LongArray(n)
    }

    /**
     * Mesh faces far to near, culling the ones facing away and shading the rest with one
     * directional light (desktop `draw_faces`).
     */
    private fun DrawScope.drawArm(
        p: Projector,
        mesh: ArmMesh,
        alpha: Float,
        /** Faces from here on are the body: it does not fade with the arm. */
        armFaces: Int,
    ) {
        val n = mesh.size
        ensureCapacity(n)
        val v = mesh.vertices
        val normals = mesh.normals
        val minRadius = 0.4f * dp
        val minArea = dp * dp
        var drawn = 0
        for (f in 0 until n) {
            val o = f * 12
            val cx = (v[o] + v[o + 3] + v[o + 6] + v[o + 9]) * 0.25
            val cy = (v[o + 1] + v[o + 4] + v[o + 7] + v[o + 10]) * 0.25
            val cz = (v[o + 2] + v[o + 5] + v[o + 8] + v[o + 11]) * 0.25
            val nx = normals[f * 3]
            val ny = normals[f * 3 + 1]
            val nz = normals[f * 3 + 2]
            if (nx * (p.eyeX - cx) + ny * (p.eyeY - cy) + nz * (p.eyeZ - cz) <= 0.0) continue
            var visible = true
            var depthSum = 0.0
            for (k in 0..3) {
                if (!p.project(v[o + k * 3], v[o + k * 3 + 1], v[o + k * 3 + 2])) {
                    visible = false
                    break
                }
                sx[k] = p.x
                sy[k] = p.y
                depthSum += p.depth
            }
            if (!visible) continue
            val depth = depthSum * 0.25
            // Triangles repeat a vertex: a zero-length edge would only add a spike.
            var m = 0
            for (k in 0..3) {
                if (m == 0 || abs(qx[m - 1] - sx[k]) > 0.01f || abs(qy[m - 1] - sy[k]) > 0.01f) {
                    qx[m] = sx[k]
                    qy[m] = sy[k]
                    m++
                }
            }
            if (m > 1 && hypot(qx[0] - qx[m - 1], qy[0] - qy[m - 1]) < 0.01f) m--
            if (m < 3) continue
            var mx = 0f
            var my = 0f
            for (k in 0 until m) {
                mx += qx[k]
                my += qy[k]
            }
            mx /= m
            my /= m
            var radius = 0f
            var twiceArea = 0f
            for (k in 0 until m) {
                radius += hypot(qx[k] - mx, qy[k] - my)
                val k2 = (k + 1) % m
                twiceArea += qx[k] * qy[k2] - qx[k2] * qy[k]
            }
            radius /= m
            // Edge-on faces cover nothing; growing each face a little closes the seams.
            if (radius < minRadius || abs(twiceArea) < minArea) continue
            val grow = 1f + 0.6f * dp / radius
            val so = drawn * 8
            for (k in 0 until m) {
                screen[so + k * 2] = mx + (qx[k] - mx) * grow
                screen[so + k * 2 + 1] = my + (qy[k] - my) * grow
            }
            counts[drawn] = m
            // Depth darkens the far side instead of fading it out: the limb stays solid.
            val lit = ((0.38 + 0.62 * max(0.0, nx * p.lightX + ny * p.lightY + nz * p.lightZ)) * (0.7 + 0.3 * p.fade(depth))).toFloat()
            val c = mesh.colors[f]
            val r = min(255f, ((c shr 16) and 0xFF) * lit).toInt()
            val g = min(255f, ((c shr 8) and 0xFF) * lit).toInt()
            val b = min(255f, (c and 0xFF) * lit).toInt()
            val a = ((if (f < armFaces) alpha else 1f) * 255f).coerceIn(0f, 255f).toInt()
            faceColors[drawn] = (a shl 24) or (r shl 16) or (g shl 8) or b
            // Markings sit on the hand surface: drawn after what is under them.
            val order = (if (mesh.decals[f]) depth - 0.05 else depth).toFloat().coerceAtLeast(0f)
            keys[drawn] = (java.lang.Float.floatToRawIntBits(order).toLong() shl 32) or drawn.toLong()
            drawn++
        }
        java.util.Arrays.sort(keys, 0, drawn)
        for (j in drawn - 1 downTo 0) {
            val idx = (keys[j] and 0xFFFFFFFFL).toInt()
            val so = idx * 8
            path.rewind()
            path.moveTo(screen[so], screen[so + 1])
            for (k in 1 until counts[idx]) path.lineTo(screen[so + k * 2], screen[so + k * 2 + 1])
            path.close()
            drawPath(path, Color(faceColors[idx]))
        }
    }

    /** The glowing blade from the fingertips to the blade tip (desktop `draw_arm`). */
    private fun DrawScope.drawBlade(
        p: Projector,
        sk: ArmSkeleton,
        alpha: Float,
    ) {
        val f = sk.forearmDir
        val rx = sk.wrist.x + f.x * HAND_VISUAL_LENGTH
        val ry = sk.wrist.y + f.y * HAND_VISUAL_LENGTH
        val rz = sk.wrist.z + f.z * HAND_VISUAL_LENGTH
        val tip = sk.bladeTip
        line3(p, rx, ry, rz, tip.x, tip.y, tip.z, 14f, BLADE_GLOW.copy(alpha = 0.30f * alpha))
        line3(p, rx, ry, rz, tip.x, tip.y, tip.z, 5f, Color.White.copy(alpha = alpha))
    }

    private fun DrawScope.drawTrail(
        p: Projector,
        trail: Trail3d,
    ) {
        if (trail.count < 2) return
        poly.rewind()
        var started = false
        for (i in 0 until trail.count) {
            if (!p.project(trail.x(i), trail.y(i), trail.z(i))) continue
            if (started) {
                poly.lineTo(p.x, p.y)
            } else {
                poly.moveTo(p.x, p.y)
                started = true
            }
        }
        if (started) drawPath(poly, GAME.primary.copy(alpha = 0.5f), style = stroke3)
    }

    // ---- 3D PNF diagonal

    private fun cacheGuide(round: Round3d) {
        if (guideFor === round) return
        guideFor = round
        val path = round.trajectory
        for (i in 0..40) {
            val q = path.point(i / 40.0)
            guide[i * 3] = q.x
            guide[i * 3 + 1] = q.y
            guide[i * 3 + 2] = q.z
        }
        for ((k, t) in ARROW_STATIONS.withIndex()) {
            val a = path.point(t)
            val b = a + path.tangent(t).scale(0.07)
            arrows[k * 6] = a.x
            arrows[k * 6 + 1] = a.y
            arrows[k * 6 + 2] = a.z
            arrows[k * 6 + 3] = b.x
            arrows[k * 6 + 4] = b.y
            arrows[k * 6 + 5] = b.z
        }
    }

    /** Guide path, start and target zones lit by phase, and the fruit (desktop `draw_round`). */
    private fun DrawScope.drawRound(
        p: Projector,
        round: Round3d,
    ) {
        cacheGuide(round)
        if (round.config.assistance.showsGuide()) {
            poly.rewind()
            var started = false
            for (i in 0..40) {
                if (!p.project(guide[i * 3], guide[i * 3 + 1], guide[i * 3 + 2])) continue
                if (started) {
                    poly.lineTo(p.x, p.y)
                } else {
                    poly.moveTo(p.x, p.y)
                    started = true
                }
            }
            if (started) drawPath(poly, GUIDE, style = guideStroke)
            for (k in 0 until 3) {
                val o = k * 6
                line3(p, arrows[o], arrows[o + 1], arrows[o + 2], arrows[o + 3], arrows[o + 4], arrows[o + 5], 9f, ARROW)
            }
        }
        val startLit = round.phase == Phase.GO_TO_START || round.phase == Phase.RETURN
        val endLit = round.phase == Phase.SWIPE
        zone(p, round.trajectory.start, if (startLit) GAME.primary else ZONE_IDLE, startLabel, startLit)
        zone(p, round.trajectory.end, if (endLit) GOLD else ZONE_IDLE, targetLabel, endLit)
        for (i in round.fruits.indices) {
            val fruit = round.fruits[i]
            if (fruit.sliced) continue
            dropShadow(p, fruit.pos, fruit.radius * 0.8)
            if (!p.project(fruit.pos)) continue
            val r = fruit.radius.toFloat() * p.scale
            if (r < 0.5f) continue
            val fade = p.fade(p.depth)
            val center = Offset(p.x, p.y)
            // A shaded sphere: lit from the upper left, darker toward the rim.
            val colors = fruitGradients.getValue(fruit.kind)
            drawCircle(
                brush = Brush.radialGradient(colors, center = Offset(p.x - r * 0.35f, p.y - r * 0.35f), radius = r * 1.45f),
                radius = r,
                center = center,
                alpha = fade,
            )
            drawCircle(HIGHLIGHT.copy(alpha = HIGHLIGHT.alpha * fade), radius = r * 0.28f, center = Offset(p.x - r * 0.3f, p.y - r * 0.3f))
            drawCircle(FRUIT_RIM, radius = r, center = center, style = rimStroke)
            if (fruit.kind == FruitKind.APPLE || fruit.kind == FruitKind.PLUM) {
                drawLine(STEM, Offset(p.x, p.y - r * 0.8f), Offset(p.x + r * 0.12f, p.y - r * 1.25f), strokeWidth = r * 0.12f, cap = StrokeCap.Round)
                drawOval(LEAF, topLeft = Offset(p.x + r * 0.08f, p.y - r * 1.26f), size = Size(r * 0.6f, r * 0.28f))
            }
        }
    }

    private fun DrawScope.zone(
        p: Projector,
        at: Vec3,
        color: Color,
        label: TextLayoutResult,
        lit: Boolean,
    ) {
        dropShadow(p, at, 0.1)
        if (!p.project(at)) return
        val r = ZONE_ENTER.toFloat() * p.scale
        val center = Offset(p.x, p.y)
        if (lit) drawCircle(color.copy(alpha = 0.16f), radius = r, center = center)
        drawCircle(color, radius = r, center = center, style = stroke3)
        centered(label, p.x, p.y - r - 12f * dp, color)
    }

    // ---- Reach games

    private fun numberLabel(i: Int): TextLayoutResult {
        val index = i.coerceIn(0, numberLabels.size - 1)
        return numberLabels[index] ?: measurer.measure("${index + 1}", numberStyle).also { numberLabels[index] = it }
    }

    /** Glowing targets on a sphere around the shoulder, with the hold ring (desktop `game_canvas_reach`). */
    private fun DrawScope.drawReach(
        p: Projector,
        round: ReachRound,
        time: Double,
    ) {
        poly.rewind()
        var started = false
        for (i in round.targets.indices) {
            if (!p.project(round.targets[i].anchor(round.reach))) continue
            if (started) {
                poly.lineTo(p.x, p.y)
            } else {
                poly.moveTo(p.x, p.y)
                started = true
            }
        }
        if (started) drawPath(poly, GAME.primary.copy(alpha = 0.25f), style = stroke2)
        val pulse = (0.5 + 0.5 * sin(time * 4.0)).toFloat()
        for (i in round.targets.indices) {
            val anchor = round.targets[i].anchor(round.reach)
            val current = !round.finished() && i == round.index
            if (current) dropShadow(p, anchor, 0.06)
            if (!p.project(anchor)) continue
            val radius = (0.075f * p.scale).coerceIn(8f * dp, 60f * dp)
            val done = round.rep > 0 || i < round.index
            val color =
                when {
                    current -> GAME.primary
                    done -> GAME.plan.copy(alpha = 0.45f)
                    else -> GAME.faint.copy(alpha = 0.9f)
                }
            val center = Offset(p.x, p.y)
            if (current) drawCircle(GAME.primary.copy(alpha = 0.10f + 0.10f * pulse), radius = radius * (1.5f + 0.15f * pulse), center = center)
            drawCircle(color.copy(alpha = 0.35f), radius = radius, center = center)
            drawCircle(color, radius = radius, center = center, style = stroke3)
            if (current && round.hold > 0.0) {
                val held = (round.hold / round.kind.holdSeconds()).coerceIn(0.0, 1.0).toFloat()
                drawCircle(GAME.primary.copy(alpha = 0.6f), radius = radius * held, center = center)
                val ring = radius * 1.3f
                drawArc(
                    GOLD,
                    startAngle = -90f,
                    sweepAngle = 360f * held,
                    useCenter = false,
                    topLeft = Offset(p.x - ring, p.y - ring),
                    size = Size(2f * ring, 2f * ring),
                    style = stroke4,
                )
            }
            centered(numberLabel(i), p.x, p.y, if (current) GAME.onPrimary else color.copy(alpha = 1f))
        }
    }

    // ---- The apple

    /** The outline, the traced part and the glowing goal (desktop `game_canvas_apple3d`). */
    private fun DrawScope.drawApple(
        p: Projector,
        round: Apple3dRound,
        time: Double,
    ) {
        if (round.pause > 0.0) return
        val tracer = round.tracer
        val pts = tracer.path.points
        if (pts.isEmpty()) return
        poly.rewind()
        var started = false
        for (i in 0..pts.size) {
            if (!p.project(pts[i % pts.size])) continue
            if (started) {
                poly.lineTo(p.x, p.y)
            } else {
                poly.moveTo(p.x, p.y)
                started = true
            }
        }
        if (started) drawPath(poly, APPLE_OUTLINE.copy(alpha = 0.55f), style = stroke3)
        // Stem on top of the outline, so the shape reads as an apple.
        var cx = 0.0
        var cy = 0.0
        var cz = 0.0
        for (i in pts.indices) {
            cx += pts[i].x
            cy += pts[i].y
            cz += pts[i].z
        }
        cx /= pts.size
        cy /= pts.size
        cz /= pts.size
        val top = cz + tracer.path.radius * 0.78
        line3(p, cx, cy, top, cx, cy, top + tracer.path.radius * 0.35, 7f, STEM)
        if (p.project(cx, cy, top + tracer.path.radius * 0.3)) {
            val leaf = tracer.path.radius.toFloat() * p.scale
            drawOval(LEAF, topLeft = Offset(p.x + leaf * 0.05f, p.y - leaf * 0.12f), size = Size(leaf * 0.5f, leaf * 0.22f))
        }
        val traced = min(tracer.next, pts.size)
        if (traced >= 2) {
            poly.rewind()
            started = false
            for (i in 0 until traced) {
                if (!p.project(pts[i])) continue
                if (started) {
                    poly.lineTo(p.x, p.y)
                } else {
                    poly.moveTo(p.x, p.y)
                    started = true
                }
            }
            if (started) drawPath(poly, GAME.plan, style = stroke5)
        }
        val goal = tracer.goal()
        dropShadow(p, goal, 0.05)
        if (!p.project(goal)) return
        val r = (tracer.tolerance.toFloat() * p.scale).coerceIn(8f * dp, 60f * dp)
        val pulse = (0.5 + 0.5 * sin(time * 4.0)).toFloat()
        val center = Offset(p.x, p.y)
        drawCircle(GAME.primary.copy(alpha = 0.14f + 0.14f * pulse), radius = r * (1.3f + 0.2f * pulse), center = center)
        drawCircle(GAME.primary.copy(alpha = 0.3f), radius = r, center = center)
        drawCircle(GAME.primary, radius = r, center = center, style = stroke3)
        if (!tracer.started) centered(appleStartLabel, p.x, p.y - r - 14f * dp, GAME.primary)
    }

    // ---- Effects

    private fun DrawScope.drawEffects(
        p: Projector,
        fx: Effects3d,
    ) {
        for (i in 0 until fx.halves) {
            if (!p.project(fx.halfPos[i * 3], fx.halfPos[i * 3 + 1], fx.halfPos[i * 3 + 2])) continue
            val r = fx.halfRadius[i].toFloat() * p.scale
            if (r < 0.5f) continue
            val alpha = fx.halfAlpha(i)
            val base = -fx.halfAngle[i] + if (fx.halfSide[i] > 0.0) 0.0 else PI
            val start = Math.toDegrees(-(base + PI)).toFloat()
            val topLeft = Offset(p.x - r, p.y - r)
            val box = Size(2f * r, 2f * r)
            drawArc(Color(fx.halfFlesh[i]), start, 180f, useCenter = true, topLeft = topLeft, size = box, alpha = alpha)
            drawArc(Color(fx.halfSkin[i]), start, 180f, useCenter = false, topLeft = topLeft, size = box, alpha = alpha, style = Stroke(r * 0.22f))
        }
        val minDot = 1.5f * dp
        for (i in 0 until fx.particles) {
            if (!p.project(fx.particlePos[i * 3], fx.particlePos[i * 3 + 1], fx.particlePos[i * 3 + 2])) continue
            val a = (fx.particleLife[i] / fx.particleMaxLife[i]).toFloat().coerceIn(0f, 1f)
            drawCircle(Color(fx.particleColor[i]), radius = max(fx.particleSize[i].toFloat() * p.scale, minDot), center = Offset(p.x, p.y), alpha = a)
        }
        for (i in 0 until fx.rings) {
            if (!p.project(fx.ringPos[i * 3], fx.ringPos[i * 3 + 1], fx.ringPos[i * 3 + 2])) continue
            val k = fx.ringProgress(i).coerceIn(0f, 1f)
            drawCircle(
                Color(fx.ringColor[i]),
                radius = (0.05f + 0.25f * k) * p.scale,
                center = Offset(p.x, p.y),
                alpha = 1f - k,
                style = Stroke((4f * (1f - k) + 1f) * dp),
            )
        }
        for (i in 0 until fx.popups) {
            if (!p.project(fx.popupPos[i * 3], fx.popupPos[i * 3 + 1], fx.popupPos[i * 3 + 2])) continue
            val layout =
                fx.popupLayout[i]
                    ?: measurer.measure(fx.popupText[i], if (fx.popupBig[i]) bigPopupStyle else popupStyle).also { fx.popupLayout[i] = it }
            val a = (fx.popupLife[i] / fx.popupMaxLife[i]).toFloat().coerceIn(0f, 1f)
            centered(layout, p.x, p.y, Color(fx.popupColor[i]), a)
        }
    }

    private companion object {
        val ARROW_STATIONS = doubleArrayOf(0.3, 0.55, 0.8)
    }
}

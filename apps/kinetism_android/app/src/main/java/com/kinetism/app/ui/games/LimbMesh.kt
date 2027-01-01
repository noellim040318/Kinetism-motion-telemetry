package com.kinetism.app.ui.games

import com.kinetism.domain.clinical.Side
import com.kinetism.domain.kinematics.ArmSkeleton
import com.kinetism.domain.math.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Procedural 3D arm mesh (desktop `ui/limb3d.rs`): tapered limb segments, joints, a flattened
 * palm with fingers and a thumb, as lit quads for the painter's algorithm. Visual only: it follows
 * the skeleton and adds no tracking, scoring or rotation math. The palm side is light with crease
 * lines, the back of the hand darker with knuckle dots, and the thumb sits on one side only.
 *
 * The mesh is rebuilt every frame into reusable primitive buffers, so drawing the arm allocates
 * nothing per face; [ArmMesh.face] gives an object view for tests.
 */

const val MESH_SIDES: Int = 10
private const val LAT = 5
private const val TAU = 2.0 * PI

/** Palm and finger length along the forearm axis (arm lengths). */
const val PALM_LENGTH: Double = 0.11
const val FINGER_LENGTH: Double = 0.10

/** Where the visible hand ends (the blade starts here visually). */
const val HAND_VISUAL_LENGTH: Double = PALM_LENGTH + FINGER_LENGTH
const val PALM_WIDTH: Double = 0.125
private const val PALM_THICKNESS = 0.05

/** Room for the measured arm and the rest of the body. */
const val FIGURE_CAPACITY: Int = 2400

/** Half the distance between the shoulder joints (arm lengths). */
const val HALF_SHOULDERS: Double = 0.34

/** Mesh colours, ARGB (desktop `limb3d.rs`). */
object LimbColors {
    const val SLEEVE: Int = 0xFF2E8F83.toInt()
    const val SKIN: Int = 0xFFD9A67F.toInt()
    const val PALM: Int = 0xFFF6D6BA.toInt()
    const val BACK_OF_HAND: Int = 0xFF9C6647.toInt()
    const val HAND_SIDE: Int = 0xFFC28C68.toInt()
    const val PALM_LINE: Int = 0xFFBB8462.toInt()
    const val KNUCKLE: Int = 0xFF7C4D34.toInt()

    /** Unmeasured context: deliberately greyer than the measured arm. */
    const val BODY_CLOTH: Int = 0xFF56646E.toInt()
    const val BODY_SKIN: Int = 0xFF8D8A88.toInt()
}

/** One lit quad (a triangle repeats a vertex), as an object for tests. */
class Face(
    val v: List<Vec3>,
    /** Outward unit normal. */
    val n: Vec3,
    val color: Int,
    /** Markings on the hand: drawn just in front of the surface they sit on. */
    val decal: Boolean,
) {
    fun center(): Vec3 = (v[0] + v[1] + v[2] + v[3]).scale(0.25)

    /** Faces turned away from the eye are not drawn. */
    fun frontFacing(eye: Vec3): Boolean = n.dot(eye - center()) > 0.0
}

/** What the palm is facing in the body frame (x right, y forward, z up). */
fun palmFacing(palmNormal: Vec3): String = when {
    palmNormal.z > 0.6 -> "up"
    palmNormal.z < -0.6 -> "down"
    else -> "sideways"
}

/** The whole arm as face objects (tests and inspection; drawing uses [ArmMesh] directly). */
fun armFaces(sk: ArmSkeleton): List<Face> = ArmMesh().build(sk).faces()

private val UPPER_PROFILE = doubleArrayOf(0.0, 0.085, 0.5, 0.088, 1.0, 0.078)
private val LOWER_UPPER_PROFILE = doubleArrayOf(0.0, 0.078, 0.5, 0.07, 1.0, 0.064)
private val FOREARM_PROFILE = doubleArrayOf(0.0, 0.066, 0.25, 0.07, 1.0, 0.04)
private val THUMB_PROFILE = doubleArrayOf(0.0, 0.026, 0.6, 0.024, 1.0, 0.019)
private val FINGER_LINES = doubleArrayOf(-0.034, 0.0, 0.034)
private val KNUCKLES = doubleArrayOf(-0.045, -0.015, 0.015, 0.045)

/**
 * The arm mesh in primitive buffers: per face four corners ([vertices], x/y/z each), the outward
 * unit normal ([normals]), the ARGB colour and the decal flag. [build] refills it.
 */
class ArmMesh(
    val capacity: Int = 448,
) {
    var size: Int = 0
        private set
    val vertices: DoubleArray = DoubleArray(capacity * 12)
    val normals: DoubleArray = DoubleArray(capacity * 3)
    val colors: IntArray = IntArray(capacity)
    val decals: BooleanArray = BooleanArray(capacity)

    // Scratch points of the primitive being built.
    private val px = DoubleArray(SCRATCH)
    private val py = DoubleArray(SCRATCH)
    private val pz = DoubleArray(SCRATCH)

    // Cross-section basis of the last tube.
    private var ux = 0.0
    private var uy = 0.0
    private var uz = 0.0
    private var vx = 0.0
    private var vy = 0.0
    private var vz = 0.0

    // Hand frame: wrist, fingers (f), thumb side (t), out of the palm (n).
    private var hwx = 0.0
    private var hwy = 0.0
    private var hwz = 0.0
    private var hfx = 0.0
    private var hfy = 0.0
    private var hfz = 0.0
    private var htx = 0.0
    private var hty = 0.0
    private var htz = 0.0
    private var hnx = 0.0
    private var hny = 0.0
    private var hnz = 0.0

    fun clear() {
        size = 0
    }

    /**
     * The rest of the seated body, appended after the measured arm (body frame, arm lengths,
     * the measured shoulder at the origin). Nothing here is measured: it is drawn muted, as
     * context. The trunk, the legs and the other arm never move.
     */
    fun appendBody(side: Side): ArmMesh {
        // Trunk centre line, on the far side of the measured shoulder.
        val cx = -side.sign * HALF_SHOULDERS
        val cloth = LimbColors.BODY_CLOTH
        val skin = LimbColors.BODY_SKIN
        // Neck and head, with a small nose so the facing direction reads.
        tube(cx, 0.0, 0.04, cx, 0.02, 0.24, NECK_PROFILE, 0.0, 1.0, 0.0, skin)
        sphere(cx, 0.03, 0.39, 0.17, skin)
        sphere(cx, 0.20, 0.37, 0.035, skin)
        // Torso: flatter front to back than it is wide.
        tube(cx, 0.0, 0.08, cx, 0.0, -0.90, TORSO_PROFILE, 0.0, 1.0, 0.0, cloth, 0.55)
        // Shoulder girdle out to both joints.
        tube(cx, 0.0, 0.0, 0.0, 0.0, 0.0, GIRDLE_PROFILE, 0.0, 1.0, 0.0, cloth)
        tube(cx, 0.0, 0.0, 2.0 * cx, 0.0, 0.0, GIRDLE_PROFILE, 0.0, 1.0, 0.0, cloth)
        // Pelvis.
        tube(cx, 0.0, -0.82, cx, 0.0, -1.02, PELVIS_PROFILE, 0.0, 1.0, 0.0, cloth, 0.7)
        for (leg in LEG_SIDES) {
            val x = cx + leg * 0.14
            tube(x, 0.0, -0.95, x, 0.72, -0.97, THIGH_PROFILE, 0.0, 0.0, 1.0, cloth)
            sphere(x, 0.72, -0.97, 0.085, cloth)
            tube(x, 0.72, -0.97, x, 0.72, -1.65, SHANK_PROFILE, 0.0, 1.0, 0.0, skin)
            sphere(x, 0.72, -1.65, 0.05, skin)
            tube(x, 0.68, -1.68, x, 0.95, -1.70, FOOT_PROFILE, 0.0, 0.0, 1.0, cloth)
        }
        // The other arm rests with its hand on the lap.
        val o = 2.0 * cx
        sphere(o, 0.0, 0.0, 0.095, cloth)
        tube(o, 0.0, 0.0, o, 0.02, -0.56, UPPER_PROFILE, 0.0, 1.0, 0.0, cloth)
        sphere(o, 0.02, -0.56, 0.068, skin)
        val hx = cx - side.sign * 0.14
        tube(o, 0.02, -0.56, hx, 0.34, -0.82, FOREARM_PROFILE, 0.0, 1.0, 0.0, skin)
        sphere(hx, 0.37, -0.84, 0.055, skin)
        return this
    }

    /** The whole arm: sleeve on the upper arm, skin on the forearm, hand. Only the upper arm while the forearm is not measured. */
    fun build(sk: ArmSkeleton): ArmMesh {
        size = 0
        val s = sk.shoulder
        val e = sk.elbow
        val w = sk.wrist
        // Upper arm: sleeve for the top part, skin below, with a slight muscle bulge.
        val mx = s.x + (e.x - s.x) * 0.55
        val my = s.y + (e.y - s.y) * 0.55
        val mz = s.z + (e.z - s.z) * 0.55
        // The hint (world y) keeps the cross-section orientation stable between frames.
        tube(s.x, s.y, s.z, mx, my, mz, UPPER_PROFILE, 0.0, 1.0, 0.0, LimbColors.SLEEVE)
        tube(mx, my, mz, e.x, e.y, e.z, LOWER_UPPER_PROFILE, 0.0, 1.0, 0.0, LimbColors.SKIN)
        sphere(s.x, s.y, s.z, 0.095, LimbColors.SLEEVE)
        sphere(e.x, e.y, e.z, 0.068, LimbColors.SKIN)
        if (!sk.forearmMeasured) return this
        // Forearm tapers toward the wrist.
        tube(e.x, e.y, e.z, w.x, w.y, w.z, FOREARM_PROFILE, 0.0, 1.0, 0.0, LimbColors.SKIN)
        sphere(w.x, w.y, w.z, 0.042, LimbColors.SKIN)
        hand(sk)
        return this
    }

    /** One tapered limb from `a` to `b` (test access to the desktop `tube`). */
    internal fun addTube(
        a: Vec3,
        b: Vec3,
        profile: List<Pair<Double, Double>>,
        hint: Vec3,
        color: Int,
    ) {
        val flat = DoubleArray(profile.size * 2)
        profile.forEachIndexed { i, (t, r) ->
            flat[i * 2] = t
            flat[i * 2 + 1] = r
        }
        tube(a.x, a.y, a.z, b.x, b.y, b.z, flat, hint.x, hint.y, hint.z, color)
    }

    fun face(i: Int): Face {
        val o = i * 12
        val v = List(4) { k -> Vec3(vertices[o + k * 3], vertices[o + k * 3 + 1], vertices[o + k * 3 + 2]) }
        return Face(v, Vec3(normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2]), colors[i], decals[i])
    }

    fun faces(): List<Face> = List(size) { face(it) }

    private fun point(
        i: Int,
        x: Double,
        y: Double,
        z: Double,
    ) {
        px[i] = x
        py[i] = y
        pz[i] = z
    }

    private fun corner(
        offset: Int,
        point: Int,
    ) {
        vertices[offset] = px[point]
        vertices[offset + 1] = py[point]
        vertices[offset + 2] = pz[point]
    }

    /** A quad of scratch points whose normal is made to point away from the inside point. */
    private fun quad(
        i0: Int,
        i1: Int,
        i2: Int,
        i3: Int,
        insideX: Double,
        insideY: Double,
        insideZ: Double,
        color: Int,
        decal: Boolean,
    ) {
        // (v1 - v0) x (v3 - v0); a triangle repeats a vertex, so fall back to (v2 - v1) x (v0 - v1).
        var ax = px[i1] - px[i0]
        var ay = py[i1] - py[i0]
        var az = pz[i1] - pz[i0]
        var bx = px[i3] - px[i0]
        var by = py[i3] - py[i0]
        var bz = pz[i3] - pz[i0]
        var nx = ay * bz - az * by
        var ny = az * bx - ax * bz
        var nz = ax * by - ay * bx
        if (sqrt(nx * nx + ny * ny + nz * nz) < 1e-12) {
            ax = px[i2] - px[i1]
            ay = py[i2] - py[i1]
            az = pz[i2] - pz[i1]
            bx = px[i0] - px[i1]
            by = py[i0] - py[i1]
            bz = pz[i0] - pz[i1]
            nx = ay * bz - az * by
            ny = az * bx - ax * bz
            nz = ax * by - ay * bx
        }
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (!len.isFinite() || len <= 1e-9) return
        nx /= len
        ny /= len
        nz /= len
        val cx = (px[i0] + px[i1] + px[i2] + px[i3]) * 0.25
        val cy = (py[i0] + py[i1] + py[i2] + py[i3]) * 0.25
        val cz = (pz[i0] + pz[i1] + pz[i2] + pz[i3]) * 0.25
        if (nx * (cx - insideX) + ny * (cy - insideY) + nz * (cz - insideZ) < 0.0) {
            nx = -nx
            ny = -ny
            nz = -nz
        }
        if (size >= capacity) return
        val o = size * 12
        corner(o, i0)
        corner(o + 3, i1)
        corner(o + 6, i2)
        corner(o + 9, i3)
        normals[size * 3] = nx
        normals[size * 3 + 1] = ny
        normals[size * 3 + 2] = nz
        colors[size] = color
        decals[size] = decal
        size++
    }

    /** Two unit vectors perpendicular to the axis (and to each other), into u and v. */
    private fun crossSectionBasis(
        axisX: Double,
        axisY: Double,
        axisZ: Double,
        hintX: Double,
        hintY: Double,
        hintZ: Double,
    ) {
        var ax = 0.0
        var ay = 0.0
        var az = 1.0
        val len = sqrt(axisX * axisX + axisY * axisY + axisZ * axisZ)
        if (len.isFinite() && len > 1e-9) {
            ax = axisX / len
            ay = axisY / len
            az = axisZ / len
        }
        // u = hint x a, else X x a, else Y x a.
        var cx = hintY * az - hintZ * ay
        var cy = hintZ * ax - hintX * az
        var cz = hintX * ay - hintY * ax
        if (sqrt(cx * cx + cy * cy + cz * cz) < 1e-6) {
            cx = 0.0
            cy = -az
            cz = ay
        }
        if (sqrt(cx * cx + cy * cy + cz * cz) < 1e-6) {
            cx = az
            cy = 0.0
            cz = -ax
        }
        val ul = sqrt(cx * cx + cy * cy + cz * cz)
        if (ul.isFinite() && ul > 1e-9) {
            ux = cx / ul
            uy = cy / ul
            uz = cz / ul
        } else {
            ux = 1.0
            uy = 0.0
            uz = 0.0
        }
        // v = a x u
        vx = ay * uz - az * uy
        vy = az * ux - ax * uz
        vz = ax * uy - ay * ux
    }

    /** Tapered limb from a to b. [profile] holds `(t along the limb, radius)` pairs, flattened. */
    private fun tube(
        aX: Double,
        aY: Double,
        aZ: Double,
        bX: Double,
        bY: Double,
        bZ: Double,
        profile: DoubleArray,
        hintX: Double,
        hintY: Double,
        hintZ: Double,
        color: Int,
        /** Flattens the cross-section along its second axis. */
        flat: Double = 1.0,
    ) {
        val stations = profile.size / 2
        val axX = bX - aX
        val axY = bY - aY
        val axZ = bZ - aZ
        val len = sqrt(axX * axX + axY * axY + axZ * axZ)
        if (len < 1e-9 || stations < 2) return
        crossSectionBasis(axX, axY, axZ, hintX, hintY, hintZ)
        for (k in 0 until stations) {
            val t = profile[k * 2]
            val r = profile[k * 2 + 1]
            for (i in 0 until MESH_SIDES) {
                val angle = TAU * i / MESH_SIDES
                val c = cos(angle)
                val s = sin(angle)
                point(
                    k * MESH_SIDES + i,
                    aX + axX * t + (ux * c + vx * s * flat) * r,
                    aY + axY * t + (uy * c + vy * s * flat) * r,
                    aZ + axZ * t + (uz * c + vz * s * flat) * r,
                )
            }
        }
        val endA = stations * MESH_SIDES
        val endB = endA + 1
        point(endA, aX, aY, aZ)
        point(endB, bX, bY, bZ)
        for (k in 0 until stations - 1) {
            val mid = (profile[k * 2] + profile[(k + 1) * 2]) * 0.5
            val ix = aX + axX * mid
            val iy = aY + axY * mid
            val iz = aZ + axZ * mid
            for (i in 0 until MESH_SIDES) {
                val next = (i + 1) % MESH_SIDES
                quad(k * MESH_SIDES + i, k * MESH_SIDES + next, (k + 1) * MESH_SIDES + next, (k + 1) * MESH_SIDES + i, ix, iy, iz, color, false)
            }
        }
        // Flat end caps: a fan at each end.
        val cx = aX + axX * 0.5
        val cy = aY + axY * 0.5
        val cz = aZ + axZ * 0.5
        cap(0, endA, cx, cy, cz, color)
        cap(stations - 1, endB, cx, cy, cz, color)
    }

    private fun cap(
        station: Int,
        end: Int,
        cx: Double,
        cy: Double,
        cz: Double,
        color: Int,
    ) {
        for (i in 0 until MESH_SIDES) {
            val next = (i + 1) % MESH_SIDES
            quad(station * MESH_SIDES + i, station * MESH_SIDES + next, end, end, cx, cy, cz, color, false)
        }
    }

    private fun sphere(
        cX: Double,
        cY: Double,
        cZ: Double,
        radius: Double,
        color: Int,
    ) {
        for (lat in 0..LAT) {
            val phi = PI * lat / LAT
            for (lon in 0 until MESH_SIDES) {
                val theta = TAU * lon / MESH_SIDES
                point(
                    lat * MESH_SIDES + lon,
                    cX + sin(phi) * cos(theta) * radius,
                    cY + sin(phi) * sin(theta) * radius,
                    cZ + cos(phi) * radius,
                )
            }
        }
        for (lat in 0 until LAT) {
            for (lon in 0 until MESH_SIDES) {
                val next = (lon + 1) % MESH_SIDES
                quad(lat * MESH_SIDES + lon, lat * MESH_SIDES + next, (lat + 1) * MESH_SIDES + next, (lat + 1) * MESH_SIDES + lon, cX, cY, cZ, color, false)
            }
        }
    }

    /** Scratch point [i] at a hand-frame position. */
    private fun handPoint(
        i: Int,
        along: Double,
        across: Double,
        out: Double,
    ) {
        point(
            i,
            hwx + hfx * along + htx * across + hnx * out,
            hwy + hfy * along + hty * across + hny * out,
            hwz + hfz * along + htz * across + hnz * out,
        )
    }

    /** Tapered box between two stations along the hand: (along), (width), (thickness). */
    private fun handBlock(
        a0: Double,
        a1: Double,
        w0: Double,
        w1: Double,
        h0: Double,
        h1: Double,
        palm: Int,
        back: Int,
        side: Int,
    ) {
        // Corner (end, sx, sy) at index end * 4 + (sx < 0) * 2 + (sy < 0).
        for (end in 0..1) {
            val a = if (end == 0) a0 else a1
            val w = if (end == 0) w0 else w1
            val th = if (end == 0) h0 else h1
            for (sxi in 0..1) {
                for (syi in 0..1) {
                    val sx = if (sxi == 0) 1.0 else -1.0
                    val sy = if (syi == 0) 1.0 else -1.0
                    handPoint(end * 4 + sxi * 2 + syi, a, sx * w * 0.5, sy * th * 0.5)
                }
            }
        }
        val mid = (a0 + a1) * 0.5
        val cx = hwx + hfx * mid
        val cy = hwy + hfy * mid
        val cz = hwz + hfz * mid

        fun c(
            end: Int,
            sx: Double,
            sy: Double,
        ): Int = end * 4 + (if (sx > 0.0) 0 else 2) + (if (sy > 0.0) 0 else 1)
        // Palm (+n), back (-n), both sides, fingertip end.
        quad(c(0, 1.0, 1.0), c(0, -1.0, 1.0), c(1, -1.0, 1.0), c(1, 1.0, 1.0), cx, cy, cz, palm, false)
        quad(c(0, 1.0, -1.0), c(0, -1.0, -1.0), c(1, -1.0, -1.0), c(1, 1.0, -1.0), cx, cy, cz, back, false)
        quad(c(0, 1.0, 1.0), c(0, 1.0, -1.0), c(1, 1.0, -1.0), c(1, 1.0, 1.0), cx, cy, cz, side, false)
        quad(c(0, -1.0, 1.0), c(0, -1.0, -1.0), c(1, -1.0, -1.0), c(1, -1.0, 1.0), cx, cy, cz, side, false)
        quad(c(1, 1.0, 1.0), c(1, -1.0, 1.0), c(1, -1.0, -1.0), c(1, 1.0, -1.0), cx, cy, cz, side, false)
    }

    /** A flat marking on the hand surface (palm creases, finger lines, knuckles). */
    private fun mark(
        a: Double,
        across: Double,
        len: Double,
        wid: Double,
        out: Double,
        color: Int,
    ) {
        handPoint(0, a, across - wid, out)
        handPoint(1, a, across + wid, out)
        handPoint(2, a + len, across + wid, out)
        handPoint(3, a + len, across - wid, out)
        val ix = hwx + hfx * a + htx * across
        val iy = hwy + hfy * a + hty * across
        val iz = hwz + hfz * a + htz * across
        quad(0, 1, 2, 3, ix, iy, iz, color, true)
    }

    private fun hand(sk: ArmSkeleton) {
        hwx = sk.wrist.x
        hwy = sk.wrist.y
        hwz = sk.wrist.z
        hfx = sk.forearmDir.x
        hfy = sk.forearmDir.y
        hfz = sk.forearmDir.z
        htx = sk.thumbDir.x
        hty = sk.thumbDir.y
        htz = sk.thumbDir.z
        hnx = sk.palmNormal.x
        hny = sk.palmNormal.y
        hnz = sk.palmNormal.z
        // Palm, then fingers (narrower and flatter, like a mitten).
        handBlock(
            0.0,
            PALM_LENGTH,
            PALM_WIDTH * 0.85,
            PALM_WIDTH,
            PALM_THICKNESS,
            PALM_THICKNESS * 0.9,
            LimbColors.PALM,
            LimbColors.BACK_OF_HAND,
            LimbColors.HAND_SIDE,
        )
        handBlock(
            PALM_LENGTH,
            HAND_VISUAL_LENGTH,
            PALM_WIDTH,
            PALM_WIDTH * 0.8,
            PALM_THICKNESS * 0.9,
            PALM_THICKNESS * 0.6,
            LimbColors.PALM,
            LimbColors.BACK_OF_HAND,
            LimbColors.HAND_SIDE,
        )
        // Thumb: a short tapered finger on the thumb side only, angled forward.
        val baseAcross = PALM_WIDTH * 0.42
        val tipAcross = PALM_WIDTH * 0.5 + 0.075
        val tipOut = PALM_THICKNESS * 0.1
        val bx = hwx + hfx * 0.02 + htx * baseAcross
        val by = hwy + hfy * 0.02 + hty * baseAcross
        val bz = hwz + hfz * 0.02 + htz * baseAcross
        val tx = hwx + hfx * 0.115 + htx * tipAcross + hnx * tipOut
        val ty = hwy + hfy * 0.115 + hty * tipAcross + hny * tipOut
        val tz = hwz + hfz * 0.115 + htz * tipAcross + hnz * tipOut
        tube(bx, by, bz, tx, ty, tz, THUMB_PROFILE, hnx, hny, hnz, LimbColors.HAND_SIDE)
        sphere(tx, ty, tz, 0.019, LimbColors.HAND_SIDE)

        // Palm markings: two creases, a centre dot and finger separations.
        val lift = PALM_THICKNESS * 0.5 + 0.0015
        mark(0.035, 0.0, 0.006, PALM_WIDTH * 0.42, lift, LimbColors.PALM_LINE)
        mark(0.075, 0.0, 0.006, PALM_WIDTH * 0.36, lift * 0.98, LimbColors.PALM_LINE)
        mark(0.05, 0.0, 0.014, 0.014, lift, LimbColors.PALM_LINE)
        for (across in FINGER_LINES) {
            mark(PALM_LENGTH, across, FINGER_LENGTH * 0.92, 0.0025, lift * 0.9, LimbColors.PALM_LINE)
        }
        // Back of hand: knuckle dots.
        val knuckleOut = -(PALM_THICKNESS * 0.45 + 0.0015)
        for (across in KNUCKLES) {
            handPoint(0, 0.095, across - 0.008, knuckleOut)
            handPoint(1, 0.095, across + 0.008, knuckleOut)
            handPoint(2, 0.111, across + 0.008, knuckleOut)
            handPoint(3, 0.111, across - 0.008, knuckleOut)
            quad(
                0,
                1,
                2,
                3,
                hwx + hfx * 0.1 + htx * across,
                hwy + hfy * 0.1 + hty * across,
                hwz + hfz * 0.1 + htz * across,
                LimbColors.KNUCKLE,
                true,
            )
        }
    }

    private companion object {
        val NECK_PROFILE = doubleArrayOf(0.0, 0.075, 1.0, 0.065)
        val TORSO_PROFILE = doubleArrayOf(0.0, 0.16, 0.12, 0.27, 0.6, 0.20, 1.0, 0.24)
        val GIRDLE_PROFILE = doubleArrayOf(0.0, 0.11, 1.0, 0.085)
        val PELVIS_PROFILE = doubleArrayOf(0.0, 0.24, 1.0, 0.18)
        val THIGH_PROFILE = doubleArrayOf(0.0, 0.13, 1.0, 0.085)
        val SHANK_PROFILE = doubleArrayOf(0.0, 0.08, 0.3, 0.085, 1.0, 0.045)
        val FOOT_PROFILE = doubleArrayOf(0.0, 0.06, 1.0, 0.04)
        val LEG_SIDES = doubleArrayOf(-1.0, 1.0)

        /** Enough scratch points for the largest primitive (a sphere: (LAT + 1) * MESH_SIDES). */
        const val SCRATCH = 64
    }
}

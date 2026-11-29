package com.groundzero.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin

/**
 * Interleaved, non-indexed triangle mesh used by every hologram layer.
 *
 * Map frame: X = east, Y = up, Z = south (i.e. -north), metres. Matches the AR world frame
 * convention (Y up, -Z forward) once rotated to true north.
 *
 * Layout per vertex ([STRIDE] floats):
 *  - position xyz
 *  - normal xyz
 *  - barycentric xyz: wireframe edge mask. The edge opposite vertex i is drawn as a glowing
 *    line where component i reaches 0. Hidden edges carry 1 in that component on all three
 *    vertices so they never light up (roof diagonals, quad diagonals, ...).
 *  - attr0: feature id (1-based index of building/road; 0 = none) or distance along a path
 *  - attr1: layer specific (height ratio for buildings, class weight for roads, side for paths)
 */
class HoloMesh(val data: FloatArray, val vertexCount: Int) {
    val triangleCount get() = vertexCount / 3

    fun position(v: Int): Triple<Float, Float, Float> =
        Triple(data[v * STRIDE], data[v * STRIDE + 1], data[v * STRIDE + 2])

    fun attr0(v: Int) = data[v * STRIDE + 9]

    companion object {
        const val STRIDE = 11
        const val BYTES_PER_VERTEX = STRIDE * 4
        val EMPTY = HoloMesh(FloatArray(0), 0)
    }
}

class MeshWriter(initialVertices: Int = 1024) {
    private var buf = FloatArray(initialVertices * HoloMesh.STRIDE)
    private var size = 0
    val vertexCount get() = size / HoloMesh.STRIDE

    private fun ensure(extra: Int) {
        if (size + extra > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + extra))
    }

    private fun vertex(p: DoubleArray, n: DoubleArray, bx: Float, by: Float, bz: Float, a0: Float, a1: Float) {
        ensure(HoloMesh.STRIDE)
        buf[size++] = p[0].toFloat(); buf[size++] = p[1].toFloat(); buf[size++] = p[2].toFloat()
        buf[size++] = n[0].toFloat(); buf[size++] = n[1].toFloat(); buf[size++] = n[2].toFloat()
        buf[size++] = bx; buf[size++] = by; buf[size++] = bz
        buf[size++] = a0; buf[size++] = a1
    }

    /**
     * Emits a triangle. show01/show12/show20 control which edges glow.
     * attr arrays give per-vertex (attr0, attr1).
     */
    fun tri(
        p0: DoubleArray, p1: DoubleArray, p2: DoubleArray, n: DoubleArray,
        show01: Boolean, show12: Boolean, show20: Boolean,
        a0: FloatArray, a1: FloatArray,
    ) {
        // edge 12 is opposite v0 -> component x; edge 20 opposite v1 -> y; edge 01 opposite v2 -> z.
        val hx = if (show12) 0f else 1f
        val hy = if (show20) 0f else 1f
        val hz = if (show01) 0f else 1f
        vertex(p0, n, 1f, hy, hz, a0[0], a1[0])
        vertex(p1, n, hx, 1f, hz, a0[1], a1[1])
        vertex(p2, n, hx, hy, 1f, a0[2], a1[2])
    }

    fun tri(
        p0: DoubleArray, p1: DoubleArray, p2: DoubleArray, n: DoubleArray,
        show01: Boolean, show12: Boolean, show20: Boolean, a0: Float, a1: Float,
    ) = tri(p0, p1, p2, n, show01, show12, show20, floatArrayOf(a0, a0, a0), floatArrayOf(a1, a1, a1))

    fun build() = HoloMesh(buf.copyOf(size), vertexCount)
}

object MeshBuilder {
    private val UP = doubleArrayOf(0.0, 1.0, 0.0)

    /** Map-frame point from local (east, north) + height. */
    fun p(v: Vec2, h: Double) = doubleArrayOf(v.x, h, -v.y)

    /** Corner threshold: vertical edges are only drawn where the outline turns sharply. */
    private const val CORNER_COS = 0.94 // ~20°

    fun buildings(buildings: List<Building>, heightScale: Double = 1.0): HoloMesh {
        val w = MeshWriter(buildings.size * 40)
        buildings.forEachIndexed { bi, b -> building(w, b, (bi + 1).toFloat(), heightScale) }
        return w.build()
    }

    fun building(w: MeshWriter, b: Building, featureId: Float, heightScale: Double = 1.0) {
        val ring = b.outline
        val n = ring.size
        if (n < 3) return
        val top = b.height * heightScale
        val bottom = b.minHeight * heightScale
        val corner = BooleanArray(n) { i ->
            val prev = ring[(i + n - 1) % n]
            val cur = ring[i]
            val next = ring[(i + 1) % n]
            val d1 = (cur - prev).normalized()
            val d2 = (next - cur).normalized()
            d1.dot(d2) < CORNER_COS
        }
        val rBottom = (bottom / top).toFloat()
        for (i in 0 until n) {
            val a = ring[i]
            val bb = ring[(i + 1) % n]
            val d = (bb - a).normalized()
            // CCW outline: interior on the left, so outward normal is to the right (d.y, -d.x) in EN.
            val nrm = doubleArrayOf(d.y, 0.0, d.x)
            val a0 = p(a, bottom); val b0 = p(bb, bottom); val b1 = p(bb, top); val a1 = p(a, top)
            w.tri(a0, b0, b1, nrm, show01 = true, show12 = corner[(i + 1) % n], show20 = false,
                a0 = floatArrayOf(featureId, featureId, featureId), a1 = floatArrayOf(rBottom, rBottom, 1f))
            w.tri(a0, b1, a1, nrm, show01 = false, show12 = true, show20 = false,
                a0 = floatArrayOf(featureId, featureId, featureId), a1 = floatArrayOf(rBottom, 1f, 1f))
        }
        val tris = Triangulator.triangulate(ring)
        var t = 0
        while (t < tris.size) {
            w.tri(p(ring[tris[t]], top), p(ring[tris[t + 1]], top), p(ring[tris[t + 2]], top), UP,
                show01 = false, show12 = false, show20 = false, a0 = featureId, a1 = 1f)
            t += 3
        }
    }

    fun roads(roads: List<Road>, elevation: Double = 0.2): HoloMesh {
        val w = MeshWriter(roads.size * 24)
        roads.forEachIndexed { ri, r ->
            val weight = when {
                r.roadClass.major -> 1f
                r.roadClass == RoadClass.FOOTWAY -> 0.35f
                else -> 0.65f
            }
            ribbon(w, r.points, r.roadClass.widthMeters, elevation + (if (r.roadClass.major) 0.05 else 0.0),
                attr0 = { (ri + 1).toFloat() }, attr1 = { weight }, caps = false)
        }
        return w.build()
    }

    /**
     * Polyline ribbon with mitred joins. attr0/attr1 receive (distanceAlong, side) so paths can
     * animate; roads pass constants.
     */
    fun ribbon(
        w: MeshWriter, pts: List<Vec2>, width: Double, y: Double,
        attr0: (Double) -> Float, attr1: (Double) -> Float, caps: Boolean = true,
    ) {
        if (pts.size < 2) return
        val clean = ArrayList<Vec2>(pts.size)
        for (v in pts) if (clean.isEmpty() || clean.last().distanceTo(v) > 1e-3) clean.add(v)
        if (clean.size < 2) return
        val half = width / 2
        val n = clean.size
        val left = ArrayList<Vec2>(n)
        val right = ArrayList<Vec2>(n)
        val along = DoubleArray(n)
        for (i in 0 until n) {
            if (i > 0) along[i] = along[i - 1] + clean[i].distanceTo(clean[i - 1])
            val dIn = if (i > 0) (clean[i] - clean[i - 1]).normalized() else null
            val dOut = if (i < n - 1) (clean[i + 1] - clean[i]).normalized() else null
            val off: Vec2 = when {
                dIn == null -> dOut!!.perpLeft() * half
                dOut == null -> dIn.perpLeft() * half
                else -> {
                    val tangent = (dIn + dOut).normalized().let { if (it.length() < 1e-6) dOut else it }
                    val miter = tangent.perpLeft()
                    val cosHalf = miter.dot(dIn.perpLeft()).coerceAtLeast(0.5) // clamp miter length to 2x
                    miter * (half / cosHalf)
                }
            }
            left.add(clean[i] + off)
            right.add(clean[i] - off)
        }
        for (i in 0 until n - 1) {
            val l0 = p(left[i], y); val r0 = p(right[i], y)
            val l1 = p(left[i + 1], y); val r1 = p(right[i + 1], y)
            val s0 = along[i]; val s1 = along[i + 1]
            w.tri(l0, r0, r1, UP, show01 = caps && i == 0, show12 = true, show20 = false,
                a0 = floatArrayOf(attr0(s0), attr0(s0), attr0(s1)),
                a1 = floatArrayOf(attr1(-1.0), attr1(1.0), attr1(1.0)))
            w.tri(l0, r1, l1, UP, show01 = false, show12 = caps && i == n - 2, show20 = true,
                a0 = floatArrayOf(attr0(s0), attr0(s1), attr0(s1)),
                a1 = floatArrayOf(attr1(-1.0), attr1(1.0), attr1(-1.0)))
        }
    }

    fun areas(areas: List<Area>, elevation: Double = 0.1): HoloMesh {
        val w = MeshWriter(areas.size * 30)
        areas.forEachIndexed { ai, a ->
            val ring = a.outline
            val n = ring.size
            val tris = Triangulator.triangulate(ring)
            val kind = if (a.kind == AreaKind.WATER) 0f else 1f
            var t = 0
            while (t < tris.size) {
                val i0 = tris[t]; val i1 = tris[t + 1]; val i2 = tris[t + 2]
                fun boundary(x: Int, y: Int) = (x + 1) % n == y || (y + 1) % n == x
                w.tri(p(ring[i0], elevation), p(ring[i1], elevation), p(ring[i2], elevation), UP,
                    boundary(i0, i1), boundary(i1, i2), boundary(i2, i0), (ai + 1).toFloat(), kind)
                t += 3
            }
        }
        return w.build()
    }

    /** Route line, [width] in map metres. attr0 = distance from start, attr1 = side (-1..1). */
    fun path(points: List<Vec2>, width: Double, elevation: Double): HoloMesh {
        val w = MeshWriter(points.size * 6)
        ribbon(w, points, width, elevation, attr0 = { it.toFloat() }, attr1 = { it.toFloat() }, caps = true)
        return w.build()
    }

    /**
     * Unit waypoint pin in its own frame (1 unit tall). attr0 = part
     * (0 diamond, 1 beam, 2 ground ring), attr1 = vertical ratio.
     */
    fun pin(): HoloMesh {
        val w = MeshWriter(128)
        val cy = 0.82; val r = 0.11; val hh = 0.16
        val top = doubleArrayOf(0.0, cy + hh, 0.0)
        val bot = doubleArrayOf(0.0, cy - hh, 0.0)
        for (k in 0 until 4) {
            val a0 = k * PI / 2; val a1 = (k + 1) * PI / 2
            val e0 = doubleArrayOf(r * cos(a0), cy, r * sin(a0))
            val e1 = doubleArrayOf(r * cos(a1), cy, r * sin(a1))
            val mid = (a0 + a1) / 2
            val nUp = normalize(doubleArrayOf(cos(mid) * hh, r, sin(mid) * hh))
            val nDn = normalize(doubleArrayOf(cos(mid) * hh, -r, sin(mid) * hh))
            w.tri(top, e0, e1, nUp, true, true, true, 0f, 1f)
            w.tri(bot, e1, e0, nDn, true, true, true, 0f, 0.8f)
        }
        // Beam: two crossed quads, faces hidden-edged so it reads as a soft light column.
        val bw = 0.012
        for (k in 0 until 2) {
            val ang = k * PI / 2
            val dx = cos(ang) * bw; val dz = sin(ang) * bw
            val nrm = doubleArrayOf(-sin(ang), 0.0, cos(ang))
            val p0 = doubleArrayOf(-dx, 0.0, -dz); val p1 = doubleArrayOf(dx, 0.0, dz)
            val p2 = doubleArrayOf(dx, cy, dz); val p3 = doubleArrayOf(-dx, cy, -dz)
            w.tri(p0, p1, p2, nrm, false, false, false, floatArrayOf(1f, 1f, 1f), floatArrayOf(0f, 0f, 1f))
            w.tri(p0, p2, p3, nrm, false, false, false, floatArrayOf(1f, 1f, 1f), floatArrayOf(0f, 1f, 1f))
        }
        ring(w, 0.16, 0.12, 48, 0.002, part = 2f)
        return w.build()
    }

    /** Player marker: chevron pointing to -Z (north when unrotated), unit size. */
    fun userMarker(): HoloMesh {
        val w = MeshWriter(64)
        val y = 0.01
        val tip = doubleArrayOf(0.0, y, -0.5)
        val l = doubleArrayOf(-0.32, y, 0.35)
        val notch = doubleArrayOf(0.0, y, 0.12)
        val r = doubleArrayOf(0.32, y, 0.35)
        w.tri(tip, l, notch, UP, true, true, false, 0f, 1f)
        w.tri(tip, notch, r, UP, false, true, true, 0f, 1f)
        ring(w, 0.62, 0.56, 40, 0.0, part = 2f)
        return w.build()
    }

    private fun ring(w: MeshWriter, outer: Double, inner: Double, seg: Int, y: Double, part: Float) {
        for (k in 0 until seg) {
            val a0 = k * 2 * PI / seg; val a1 = (k + 1) * 2 * PI / seg
            val o0 = doubleArrayOf(outer * cos(a0), y, outer * sin(a0))
            val o1 = doubleArrayOf(outer * cos(a1), y, outer * sin(a1))
            val i0 = doubleArrayOf(inner * cos(a0), y, inner * sin(a0))
            val i1 = doubleArrayOf(inner * cos(a1), y, inner * sin(a1))
            w.tri(i0, o0, o1, UP, false, true, false, part, 0f)
            w.tri(i0, o1, i1, UP, false, false, true, part, 0f)
        }
    }

    private fun normalize(v: DoubleArray): DoubleArray {
        val l = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        return doubleArrayOf(v[0] / l, v[1] / l, v[2] / l)
    }

    /**
     * Low-poly trees scattered deterministically inside parks (CITY render mode).
     * attr0 = -1 (tree marker), attr1 = 0 trunk / 1 foliage.
     */
    fun trees(areas: List<Area>, spacing: Double = 11.0, maxTrees: Int = 2500): HoloMesh {
        val w = MeshWriter(2048)
        var count = 0
        for (a in areas) {
            if (a.kind != AreaKind.PARK) continue
            val minX = a.outline.minOf { it.x }; val maxX = a.outline.maxOf { it.x }
            val minY = a.outline.minOf { it.y }; val maxY = a.outline.maxOf { it.y }
            var gy = minY + spacing / 2
            var row = 0
            while (gy < maxY && count < maxTrees) {
                var gx = minX + spacing / 2 + (if (row % 2 == 0) 0.0 else spacing / 2)
                while (gx < maxX && count < maxTrees) {
                    val h = hash(gx, gy)
                    val p = Vec2(gx + (h - 0.5) * spacing * 0.6, gy + (hash(gy, gx) - 0.5) * spacing * 0.6)
                    if (Polygons.containsPoint(a.outline, p) && h > 0.15) {
                        tree(w, p, 6.0 + h * 6.0, 2.2 + h * 1.6)
                        count++
                    }
                    gx += spacing
                }
                gy += spacing * 0.866
                row++
            }
        }
        return w.build()
    }

    private fun hash(x: Double, y: Double): Double {
        val v = sin(x * 12.9898 + y * 78.233) * 43758.5453
        return v - kotlin.math.floor(v)
    }

    private fun tree(w: MeshWriter, at: Vec2, height: Double, radius: Double) {
        val sides = 6
        val trunkH = height * 0.3
        val tr = radius * 0.18
        for (k in 0 until sides) {
            val a0 = k * 2 * PI / sides; val a1 = (k + 1) * 2 * PI / sides
            val am = (a0 + a1) / 2
            // trunk
            val t0 = doubleArrayOf(at.x + tr * cos(a0), 0.0, -(at.y + tr * sin(a0)))
            val t1 = doubleArrayOf(at.x + tr * cos(a1), 0.0, -(at.y + tr * sin(a1)))
            val t2 = doubleArrayOf(t1[0], trunkH, t1[2]); val t3 = doubleArrayOf(t0[0], trunkH, t0[2])
            val nt = doubleArrayOf(cos(am), 0.0, -sin(am))
            w.tri(t0, t1, t2, nt, false, false, false, -1f, 0f)
            w.tri(t0, t2, t3, nt, false, false, false, -1f, 0f)
            // foliage cone
            val b0 = doubleArrayOf(at.x + radius * cos(a0), trunkH, -(at.y + radius * sin(a0)))
            val b1 = doubleArrayOf(at.x + radius * cos(a1), trunkH, -(at.y + radius * sin(a1)))
            val top = doubleArrayOf(at.x, height, -at.y)
            val slope = radius / (height - trunkH)
            val nf = normalize(doubleArrayOf(cos(am), slope, -sin(am)))
            w.tri(b0, b1, top, nf, false, false, false, -1f, 1f)
            w.tri(b1, b0, doubleArrayOf(at.x, trunkH, -at.y), doubleArrayOf(0.0, -1.0, 0.0), false, false, false, -1f, 1f)
        }
    }

    @Suppress("unused")
    private fun angleBetween(a: Vec2, b: Vec2) = acos(a.normalized().dot(b.normalized()).coerceIn(-1.0, 1.0)).let { abs(it) }
}

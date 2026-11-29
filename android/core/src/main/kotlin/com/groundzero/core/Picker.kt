package com.groundzero.core

import kotlin.math.abs

/** A ray in map-frame metres (X east, Y up, Z south). */
data class Ray(val ox: Double, val oy: Double, val oz: Double, val dx: Double, val dy: Double, val dz: Double)

sealed class PickResult {
    abstract val point: Vec2 // map local (east, north)

    data class BuildingHit(val building: Building, override val point: Vec2, val hitHeight: Double) : PickResult()
    data class RoadHit(val road: Road, override val point: Vec2) : PickResult()
    data class GroundHit(override val point: Vec2) : PickResult()
}

object Picker {
    /**
     * Finds what a tap ray hits. [maxRadius] limits hits to the visible disc around [center]
     * (both in map metres), so taps on faded-out geometry are ignored.
     */
    fun pick(
        ray: Ray, data: MapData, buildingMesh: HoloMesh,
        center: Vec2, maxRadius: Double,
    ): PickResult? {
        var bestT = Double.MAX_VALUE
        var bestFeature = -1
        val d = buildingMesh.data
        val s = HoloMesh.STRIDE
        var v = 0
        while (v + 2 < buildingMesh.vertexCount) {
            val i0 = v * s; val i1 = (v + 1) * s; val i2 = (v + 2) * s
            val t = intersectTriangle(
                ray,
                d[i0].toDouble(), d[i0 + 1].toDouble(), d[i0 + 2].toDouble(),
                d[i1].toDouble(), d[i1 + 1].toDouble(), d[i1 + 2].toDouble(),
                d[i2].toDouble(), d[i2 + 1].toDouble(), d[i2 + 2].toDouble(),
            )
            if (t != null && t < bestT) {
                val hx = ray.ox + ray.dx * t
                val hz = ray.oz + ray.dz * t
                val hit = Vec2(hx, -hz)
                if (hit.distanceTo(center) <= maxRadius) {
                    bestT = t
                    bestFeature = d[i0 + 9].toInt()
                }
            }
            v += 3
        }
        if (bestFeature > 0 && bestFeature - 1 < data.buildings.size) {
            val b = data.buildings[bestFeature - 1]
            return PickResult.BuildingHit(b, b.centroid, ray.oy + ray.dy * bestT)
        }
        // Ground plane y = 0.
        if (abs(ray.dy) < 1e-9) return null
        val t = -ray.oy / ray.dy
        if (t <= 0) return null
        val g = Vec2(ray.ox + ray.dx * t, -(ray.oz + ray.dz * t))
        if (g.distanceTo(center) > maxRadius) return null
        val road = nearestRoad(data.roads, g)
        if (road != null) {
            val (r, proj, dist) = road
            if (dist <= r.roadClass.widthMeters * 1.5 + 3.0) return PickResult.RoadHit(r, proj)
        }
        return PickResult.GroundHit(g)
    }

    fun nearestRoad(roads: List<Road>, p: Vec2): Triple<Road, Vec2, Double>? {
        var best: Triple<Road, Vec2, Double>? = null
        for (r in roads) {
            for (i in 1 until r.points.size) {
                val q = closestOnSegment(p, r.points[i - 1], r.points[i])
                val dd = q.distanceTo(p)
                if (best == null || dd < best.third) best = Triple(r, q, dd)
            }
        }
        return best
    }

    fun closestOnSegment(p: Vec2, a: Vec2, b: Vec2): Vec2 {
        val ab = b - a
        val l2 = ab.dot(ab)
        if (l2 < 1e-12) return a
        val t = ((p - a).dot(ab) / l2).coerceIn(0.0, 1.0)
        return a + ab * t
    }

    /** Möller–Trumbore; returns ray parameter t or null. Double-sided. */
    fun intersectTriangle(
        r: Ray,
        ax: Double, ay: Double, az: Double,
        bx: Double, by: Double, bz: Double,
        cx: Double, cy: Double, cz: Double,
    ): Double? {
        val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
        val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
        val px = r.dy * e2z - r.dz * e2y
        val py = r.dz * e2x - r.dx * e2z
        val pz = r.dx * e2y - r.dy * e2x
        val det = e1x * px + e1y * py + e1z * pz
        if (abs(det) < 1e-12) return null
        val inv = 1.0 / det
        val tx = r.ox - ax; val ty = r.oy - ay; val tz = r.oz - az
        val u = (tx * px + ty * py + tz * pz) * inv
        if (u < 0 || u > 1) return null
        val qx = ty * e1z - tz * e1y
        val qy = tz * e1x - tx * e1z
        val qz = tx * e1y - ty * e1x
        val vv = (r.dx * qx + r.dy * qy + r.dz * qz) * inv
        if (vv < 0 || u + vv > 1) return null
        val t = (e2x * qx + e2y * qy + e2z * qz) * inv
        return if (t > 1e-9) t else null
    }
}

package com.groundzero.core

enum class RoadClass(val widthMeters: Double, val walkable: Boolean, val major: Boolean) {
    MOTORWAY(14.0, false, true),
    PRIMARY(11.0, true, true),
    SECONDARY(9.0, true, true),
    TERTIARY(8.0, true, false),
    RESIDENTIAL(6.5, true, false),
    SERVICE(4.0, true, false),
    FOOTWAY(2.5, true, false),
    OTHER(5.0, true, false);

    companion object {
        fun fromHighwayTag(tag: String): RoadClass? = when (tag) {
            "motorway", "motorway_link", "trunk", "trunk_link" -> MOTORWAY
            "primary", "primary_link" -> PRIMARY
            "secondary", "secondary_link" -> SECONDARY
            "tertiary", "tertiary_link" -> TERTIARY
            "residential", "unclassified", "living_street", "road" -> RESIDENTIAL
            "service" -> SERVICE
            "footway", "path", "pedestrian", "steps", "cycleway", "track", "bridleway" -> FOOTWAY
            "proposed", "construction", "abandoned", "platform", "raceway", "bus_stop", "elevator" -> null
            else -> OTHER
        }
    }
}

enum class AreaKind { WATER, PARK }

/** A building footprint extruded between [minHeight] and [height] metres. Outline is CCW, unclosed. */
data class Building(
    val id: Long,
    val outline: List<Vec2>,
    val height: Double,
    val minHeight: Double = 0.0,
    val name: String? = null,
    val kind: String = "yes",
    val address: String? = null,
    val levels: Int? = null,
) {
    val centroid: Vec2 by lazy { Polygons.centroid(outline) }
}

data class Road(
    val id: Long,
    val points: List<Vec2>,
    /** OSM node ids, parallel to [points]; shared ids connect the routing graph. */
    val nodeIds: List<Long>,
    val roadClass: RoadClass,
    val name: String? = null,
)

data class Area(val id: Long, val outline: List<Vec2>, val kind: AreaKind, val name: String? = null)

/** Everything GroundZero knows about the area around [origin], in local metres. */
data class MapData(
    val origin: LatLon,
    val radiusMeters: Double,
    val buildings: List<Building>,
    val roads: List<Road>,
    val areas: List<Area>,
    val source: String,
) {
    val projection: LocalProjection by lazy { LocalProjection(origin) }

    companion object {
        fun empty(origin: LatLon) = MapData(origin, 0.0, emptyList(), emptyList(), emptyList(), "none")
    }
}

object Polygons {
    /** Signed area (positive = counter-clockwise). */
    fun signedArea(p: List<Vec2>): Double {
        var a = 0.0
        for (i in p.indices) {
            val j = (i + 1) % p.size
            a += p[i].x * p[j].y - p[j].x * p[i].y
        }
        return a / 2
    }

    fun centroid(p: List<Vec2>): Vec2 {
        if (p.isEmpty()) return Vec2(0.0, 0.0)
        val a = signedArea(p)
        if (kotlin.math.abs(a) < 1e-9) {
            return Vec2(p.sumOf { it.x } / p.size, p.sumOf { it.y } / p.size)
        }
        var cx = 0.0
        var cy = 0.0
        for (i in p.indices) {
            val j = (i + 1) % p.size
            val f = p[i].x * p[j].y - p[j].x * p[i].y
            cx += (p[i].x + p[j].x) * f
            cy += (p[i].y + p[j].y) * f
        }
        return Vec2(cx / (6 * a), cy / (6 * a))
    }

    /** Normalise a ring: drop closing duplicate + consecutive duplicates, make CCW. */
    fun normalizeRing(raw: List<Vec2>): List<Vec2> {
        val out = ArrayList<Vec2>(raw.size)
        for (v in raw) {
            if (out.isEmpty() || out.last().distanceTo(v) > 0.05) out.add(v)
        }
        if (out.size > 1 && out.first().distanceTo(out.last()) <= 0.05) out.removeAt(out.size - 1)
        if (out.size < 3) return emptyList()
        return if (signedArea(out) < 0) out.reversed() else out
    }

    fun containsPoint(poly: List<Vec2>, pt: Vec2): Boolean {
        var inside = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[j]
            if ((a.y > pt.y) != (b.y > pt.y) &&
                pt.x < (b.x - a.x) * (pt.y - a.y) / (b.y - a.y) + a.x
            ) inside = !inside
            j = i
        }
        return inside
    }
}

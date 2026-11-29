package com.groundzero.core

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

/** WGS84 coordinate in decimal degrees. */
data class LatLon(val lat: Double, val lon: Double)

/** 2D vector in local map metres: x = east, y = north. */
data class Vec2(val x: Double, val y: Double) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
    operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
    operator fun times(s: Double) = Vec2(x * s, y * s)
    fun dot(o: Vec2) = x * o.x + y * o.y
    fun cross(o: Vec2) = x * o.y - y * o.x
    fun length() = sqrt(x * x + y * y)
    fun normalized(): Vec2 {
        val l = length()
        return if (l < 1e-12) Vec2(0.0, 0.0) else Vec2(x / l, y / l)
    }
    /** Left-hand perpendicular (rotate +90°, counter-clockwise). */
    fun perpLeft() = Vec2(-y, x)
    fun distanceTo(o: Vec2) = (this - o).length()
}

/**
 * Local tangent-plane projection (equirectangular around an origin). Accurate to well
 * under a metre across the few-kilometre extents GroundZero works with.
 */
class LocalProjection(val origin: LatLon) {
    private val metersPerDegLat = EARTH_RADIUS * PI / 180.0
    private val metersPerDegLon = metersPerDegLat * cos(Math.toRadians(origin.lat))

    fun toLocal(p: LatLon): Vec2 =
        Vec2((p.lon - origin.lon) * metersPerDegLon, (p.lat - origin.lat) * metersPerDegLat)

    fun toLocal(lat: Double, lon: Double): Vec2 = toLocal(LatLon(lat, lon))

    fun toLatLon(v: Vec2): LatLon =
        LatLon(origin.lat + v.y / metersPerDegLat, origin.lon + v.x / metersPerDegLon)

    companion object {
        const val EARTH_RADIUS = 6_378_137.0

        /** Great-circle distance in metres (haversine). */
        fun distance(a: LatLon, b: LatLon): Double {
            val dLat = Math.toRadians(b.lat - a.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val s = kotlin.math.sin(dLat / 2).let { it * it } +
                cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) *
                kotlin.math.sin(dLon / 2).let { it * it }
            return 2 * EARTH_RADIUS * atan2(sqrt(s), sqrt(1 - s))
        }
    }
}

object Angles {
    /** Wrap radians to (-PI, PI]. */
    fun wrap(a: Double): Double {
        var r = a % (2 * PI)
        if (r > PI) r -= 2 * PI
        if (r <= -PI) r += 2 * PI
        return r
    }

    /** Circular low-pass: move [current] towards [target] by fraction [k]. */
    fun lerpAngle(current: Double, target: Double, k: Double): Double =
        wrap(current + wrap(target - current) * k)

    fun degToCompass(deg: Double): String {
        val names = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val d = ((deg % 360) + 360) % 360
        return names[((d + 22.5) / 45).toInt() % 8]
    }
}

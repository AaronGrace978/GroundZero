package com.groundzero.core

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** Sun position (low-precision astronomical almanac, ~0.5° accuracy) for real-time lighting. */
object Sun {
    data class Position(val azimuthDeg: Double, val elevationDeg: Double) {
        /** Unit vector towards the sun in the map frame (X east, Y up, Z south). */
        fun direction(): FloatArray {
            val az = Math.toRadians(azimuthDeg); val el = Math.toRadians(elevationDeg)
            return floatArrayOf((sin(az) * cos(el)).toFloat(), sin(el).toFloat(), (-cos(az) * cos(el)).toFloat())
        }
        /** 0 = deep night, 1 = full day; smooth through twilight. */
        val daylight: Double get() = ((elevationDeg + 6.0) / 12.0).coerceIn(0.0, 1.0)
    }

    fun position(at: LatLon, epochMillis: Long): Position {
        val d = epochMillis / 86_400_000.0 - 10957.5 // days since J2000.0
        val rad = Math.PI / 180
        val g = (357.529 + 0.98560028 * d) * rad
        val q = 280.459 + 0.98564736 * d
        val l = (q + 1.915 * sin(g) + 0.020 * sin(2 * g)) * rad
        val e = (23.439 - 0.00000036 * d) * rad
        val ra = atan2(cos(e) * sin(l), cos(l))
        val dec = asin(sin(e) * sin(l))
        val gmst = (18.697374558 + 24.06570982441908 * d) % 24
        val lst = (gmst * 15 + at.lon) * rad
        val ha = lst - ra
        val lat = at.lat * rad
        val alt = asin(sin(lat) * sin(dec) + cos(lat) * cos(dec) * cos(ha))
        val az = atan2(-sin(ha), tan(dec) * cos(lat) - sin(lat) * cos(ha))
        return Position((Math.toDegrees(az) + 360) % 360, Math.toDegrees(alt))
    }
}

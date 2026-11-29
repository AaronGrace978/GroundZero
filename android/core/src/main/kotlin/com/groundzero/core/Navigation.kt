package com.groundzero.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/** A search result from the geocoder. */
data class Place(val name: String, val displayName: String, val location: LatLon, val kind: String)

/** OpenStreetMap Nominatim geocoder (free, no key; one request per second max). */
object Geocoder {
    private val json = Json { ignoreUnknownKeys = true }

    /** Nominatim-compatible search server. Override for commercial builds (paid or self-hosted). */
    @Volatile var baseUrl = "https://nominatim.openstreetmap.org"

    private var lastRequest = 0L

    /**
     * The public Nominatim policy allows at most one request per second; call this before each request
     * (it sleeps the calling background thread if needed).
     */
    @Synchronized fun throttle() {
        if (!baseUrl.contains("nominatim.openstreetmap.org")) return
        val wait = lastRequest + 1100 - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        lastRequest = System.currentTimeMillis()
    }

    fun searchUrl(query: String, near: LatLon?, limit: Int = 8): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val sb = StringBuilder("${baseUrl.trimEnd('/')}/search?format=jsonv2&addressdetails=0&limit=$limit&q=$q")
        if (near != null) {
            // Bias (not restrict) towards ~25 km around the player.
            val d = 0.25
            sb.append(String.format(Locale.US, "&viewbox=%.5f,%.5f,%.5f,%.5f", near.lon - d, near.lat + d, near.lon + d, near.lat - d))
        }
        return sb.toString()
    }

    fun parse(text: String): List<Place> {
        val arr = json.parseToJsonElement(text) as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val lat = o["lat"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = o["lon"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: return@mapNotNull null
            val display = o["display_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = o["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: display.substringBefore(',')
            val kind = (o["type"]?.jsonPrimitive?.contentOrNull ?: o["category"]?.jsonPrimitive?.contentOrNull ?: "place")
                .replace('_', ' ')
            Place(name, display, LatLon(lat, lon), kind)
        }
    }

    /** Sort results by distance from the player (nearest first). */
    fun rankByDistance(places: List<Place>, from: LatLon?): List<Place> =
        if (from == null) places else places.sortedBy { LocalProjection.distance(from, it.location) }
}

/** One manoeuvre of a route. [location] is where the manoeuvre happens. */
data class NavStep(
    val instruction: String,
    val type: String,
    val modifier: String?,
    val streetName: String?,
    val location: LatLon,
    /** Distance of the leg *after* this manoeuvre, metres. */
    val distance: Double,
)

data class NavRoute(
    val points: List<LatLon>,
    val steps: List<NavStep>,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val source: String,
    val destinationName: String,
)

/** Walking directions from the public OSRM foot router (routing.openstreetmap.de). */
object OsrmDirections {
    private val json = Json { ignoreUnknownKeys = true }

    /** OSRM-compatible walking router (path up to /route/v1/<profile>). Override for commercial builds. */
    @Volatile var baseUrl = "https://routing.openstreetmap.de/routed-foot/route/v1/driving"

    fun url(from: LatLon, to: LatLon): String = String.format(
        Locale.US,
        "%s/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true",
        baseUrl.trimEnd('/'), from.lon, from.lat, to.lon, to.lat,
    )

    fun parse(text: String, destinationName: String): NavRoute? {
        val root = json.parseToJsonElement(text).jsonObject
        if (root["code"]?.jsonPrimitive?.contentOrNull != "Ok") return null
        val route = root["routes"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val coords = route["geometry"]?.jsonObject?.get("coordinates")?.jsonArray ?: return null
        val points = coords.map { c -> val a = c.jsonArray; LatLon(a[1].jsonPrimitive.double, a[0].jsonPrimitive.double) }
        val steps = ArrayList<NavStep>()
        for (leg in route["legs"]?.jsonArray ?: JsonArray(emptyList())) {
            for (s in leg.jsonObject["steps"]?.jsonArray ?: continue) {
                val so = s.jsonObject
                val m = so["maneuver"]?.jsonObject ?: continue
                val loc = m["location"]!!.jsonArray
                val type = m["type"]?.jsonPrimitive?.contentOrNull ?: "turn"
                val modifier = m["modifier"]?.jsonPrimitive?.contentOrNull
                val name = so["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val bearingAfter = m["bearing_after"]?.jsonPrimitive?.doubleOrNull
                val exit = m["exit"]?.jsonPrimitive?.intOrNull
                steps += NavStep(
                    instruction = Instructions.text(type, modifier, name, bearingAfter, exit, destinationName),
                    type = type, modifier = modifier, streetName = name,
                    location = LatLon(loc[1].jsonPrimitive.double, loc[0].jsonPrimitive.double),
                    distance = so["distance"]?.jsonPrimitive?.double ?: 0.0,
                )
            }
        }
        return NavRoute(
            points, steps,
            route["distance"]?.jsonPrimitive?.double ?: 0.0,
            route["duration"]?.jsonPrimitive?.double ?: 0.0,
            "OSRM", destinationName,
        )
    }

}

/** Human, speakable instruction text. */
object Instructions {
    fun text(type: String, modifier: String?, name: String?, bearingAfter: Double?, exit: Int?, destination: String): String {
        val onto = name?.let { " onto $it" } ?: ""
        val dir = modifier?.let { mod -> mod.replace("uturn", "U-turn") } ?: "straight"
        return when (type) {
            "depart" -> "Head ${bearingAfter?.let { cardinal(it) } ?: "out"}${name?.let { " on $it" } ?: ""}"
            "arrive" -> "Arrive at $destination"
            "roundabout", "rotary" -> "Enter the roundabout and take the ${ordinal(exit ?: 1)} exit$onto"
            "fork" -> "Keep $dir at the fork$onto"
            "end of road" -> "At the end of the road, turn $dir$onto"
            "new name", "continue" -> if (modifier == null || modifier == "straight") "Continue straight$onto" else "Bear $dir$onto"
            "merge" -> "Merge $dir$onto"
            else -> when (modifier) {
                null, "straight" -> "Continue straight$onto"
                "uturn" -> "Make a U-turn$onto"
                else -> "Turn $dir$onto"
            }
        }
    }

    fun cardinal(bearing: Double): String {
        val names = arrayOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")
        val d = ((bearing % 360) + 360) % 360
        return names[((d + 22.5) / 45).toInt() % 8]
    }

    fun ordinal(n: Int) = when (n) { 1 -> "first"; 2 -> "second"; 3 -> "third"; 4 -> "fourth"; 5 -> "fifth"; else -> "${n}th" }

    /** "In 120 meters" style phrase. */
    fun distancePhrase(m: Double): String = when {
        m >= 950 -> String.format(Locale.US, "In %.1f kilometers", m / 1000)
        m >= 100 -> "In ${((m / 50).roundToInt() * 50)} meters"
        else -> "In ${maxOf(10, (m / 10).roundToInt() * 10)} meters"
    }

    fun arrow(modifier: String?, type: String): String = when {
        type == "arrive" -> "◎"
        type == "roundabout" || type == "rotary" -> "↻"
        modifier == null || modifier == "straight" -> "↑"
        modifier == "uturn" -> "↶"
        modifier.contains("sharp") && modifier.contains("left") -> "↰"
        modifier.contains("sharp") && modifier.contains("right") -> "↱"
        modifier.contains("slight") && modifier.contains("left") -> "↖"
        modifier.contains("slight") && modifier.contains("right") -> "↗"
        modifier.contains("left") -> "←"
        modifier.contains("right") -> "→"
        else -> "↑"
    }
}

/** Builds turn-by-turn steps for a polyline (used when routing offline on the local street graph). */
object TurnGenerator {
    fun fromLocal(route: Route, proj: LocalProjection, roads: List<Road>, destinationName: String): NavRoute {
        val pts = route.points
        val steps = ArrayList<NavStep>()
        fun nameAt(a: Vec2, b: Vec2): String? {
            val mid = (a + b) * 0.5
            val hit = Picker.nearestRoad(roads, mid) ?: return null
            return if (hit.third < 15) hit.first.name else null
        }
        fun bearing(a: Vec2, b: Vec2) = (Math.toDegrees(atan2(b.x - a.x, b.y - a.y)) + 360) % 360
        if (pts.size >= 2) {
            var legStart = 0
            val name0 = nameAt(pts[0], pts[1])
            var pending = NavStep(Instructions.text("depart", null, name0, bearing(pts[0], pts[1]), null, destinationName),
                "depart", null, name0, proj.toLatLon(pts[0]), 0.0)
            for (i in 1 until pts.size - 1) {
                val b1 = bearing(pts[i - 1], pts[i]); val b2 = bearing(pts[i], pts[i + 1])
                val turn = Angles.wrap(Math.toRadians(b2 - b1)).let { Math.toDegrees(it) }
                if (abs(turn) < 35 || pts[i].distanceTo(pts[i + 1]) < 4) continue
                steps += pending.copy(distance = pathLength(pts, legStart, i))
                legStart = i
                val modifier = when {
                    abs(turn) > 150 -> "uturn"
                    turn > 100 -> "sharp right"; turn > 55 -> "right"; turn > 0 -> "slight right"
                    turn < -100 -> "sharp left"; turn < -55 -> "left"; else -> "slight left"
                }
                val name = nameAt(pts[i], pts[i + 1])
                pending = NavStep(Instructions.text("turn", modifier, name, null, null, destinationName), "turn", modifier, name,
                    proj.toLatLon(pts[i]), 0.0)
            }
            steps += pending.copy(distance = pathLength(pts, legStart, pts.size - 1))
            steps += NavStep(Instructions.text("arrive", null, null, null, null, destinationName), "arrive", null, null,
                proj.toLatLon(pts.last()), 0.0)
        }
        val dist = route.lengthMeters
        return NavRoute(pts.map(proj::toLatLon), steps, dist, dist / 1.4, "Offline", destinationName)
    }

    private fun pathLength(p: List<Vec2>, from: Int, to: Int): Double {
        var d = 0.0
        for (k in from + 1..to) d += p[k].distanceTo(p[k - 1])
        return d
    }
}

sealed class NavEvent {
    data class Announce(val text: String, val urgent: Boolean) : NavEvent()
    data class Arrived(val text: String) : NavEvent()
    data object OffRoute : NavEvent()
}

/**
 * Tracks progress along a [NavRoute] and decides what to announce. Feed it GPS fixes; it emits
 * at most one "prepare" (≈200 m), one "approach" (≈60 m) and one "now" (≈20 m) cue per manoeuvre.
 */
class Navigator(val route: NavRoute) {
    private val proj = LocalProjection(route.points.firstOrNull() ?: LatLon(0.0, 0.0))
    private val line = route.points.map(proj::toLocal)
    var nextStep = if (route.steps.size > 1) 1 else 0; private set
    private val announced = HashSet<Pair<Int, Int>>()
    private var offCount = 0
    var distanceToNext = Double.NaN; private set
    var remaining = route.distanceMeters; private set
    var arrived = false; private set

    val currentStep: NavStep? get() = route.steps.getOrNull(nextStep)

    fun start(): List<NavEvent> {
        val first = route.steps.firstOrNull() ?: return emptyList()
        val then = currentStep?.takeIf { it !== first }
        val summary = "Route to ${route.destinationName}: ${formatDistance(route.distanceMeters)}, " +
            "about ${maxOf(1, (route.durationSeconds / 60).roundToInt())} minutes on foot."
        return listOf(NavEvent.Announce("$summary ${first.instruction}." + (then?.let { " Then ${it.instruction.lowercaseFirst()}." } ?: ""), false))
    }

    fun update(pos: LatLon): List<NavEvent> {
        if (arrived || route.steps.isEmpty()) return emptyList()
        val p = proj.toLocal(pos)
        val events = ArrayList<NavEvent>()

        // Off-route detection (debounced).
        val off = distanceToLine(p)
        offCount = if (off > 40) offCount + 1 else 0
        if (offCount == 3) events += NavEvent.OffRoute

        val step = currentStep ?: return events
        val d = LocalProjection.distance(pos, step.location)
        distanceToNext = d
        remaining = d + route.steps.drop(nextStep).sumOf { it.distance }

        if (step.type == "arrive") {
            if (d < 18) {
                arrived = true
                events += NavEvent.Arrived("You have arrived at ${route.destinationName}.")
            } else if (d < 80 && announced.add(nextStep to 1)) {
                events += NavEvent.Announce("${route.destinationName} is ${formatDistance(d)} ahead.", false)
            }
            return events
        }
        when {
            d < 22 -> {
                if (announced.add(nextStep to 2)) events += NavEvent.Announce("${step.instruction} now.", true)
                nextStep++
            }
            d < 70 -> if (announced.add(nextStep to 1)) events += NavEvent.Announce("${Instructions.distancePhrase(d)}, ${step.instruction.lowercaseFirst()}.", true)
            d < 220 -> if (announced.add(nextStep to 0)) events += NavEvent.Announce("${Instructions.distancePhrase(d)}, ${step.instruction.lowercaseFirst()}.", false)
        }
        return events
    }

    private fun distanceToLine(p: Vec2): Double {
        if (line.size < 2) return 0.0
        var best = Double.MAX_VALUE
        for (i in 1 until line.size) best = minOf(best, Picker.closestOnSegment(p, line[i - 1], line[i]).distanceTo(p))
        return best
    }

    companion object {
        fun formatDistance(m: Double) = if (m >= 1000) String.format(Locale.US, "%.1f kilometers", m / 1000)
        else "${(m / 10).roundToInt() * 10} meters"
    }
}

private fun String.lowercaseFirst() = if (isEmpty()) this else this[0].lowercaseChar() + substring(1)

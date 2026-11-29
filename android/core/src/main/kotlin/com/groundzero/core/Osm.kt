package com.groundzero.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.double
import kotlinx.serialization.json.long
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/** Builds Overpass QL for everything the hologram needs within a radius. */
object OverpassQuery {
    /** Overpass servers tried in order. Replace with your own instance(s) for commercial builds. */
    @Volatile var ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    )

    fun build(center: LatLon, radiusMeters: Int): String {
        val a = String.format(Locale.US, "(around:%d,%.7f,%.7f)", radiusMeters, center.lat, center.lon)
        return """
            [out:json][timeout:40];
            (
              way["building"]$a;
              relation["building"]["type"="multipolygon"]$a;
              way["highway"]$a;
              way["natural"="water"]$a;
              way["leisure"~"^(park|garden|pitch)$"]$a;
              way["landuse"~"^(grass|forest|recreation_ground)$"]$a;
            );
            out body geom;
        """.trimIndent()
    }
}

object OsmParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    const val DEFAULT_LEVEL_HEIGHT = 3.2

    fun parse(text: String, origin: LatLon, radiusMeters: Double, source: String = "OpenStreetMap"): MapData {
        val root = json.parseToJsonElement(text).jsonObject
        val elements = root["elements"]?.jsonArray ?: JsonArray(emptyList())
        val proj = LocalProjection(origin)
        val buildings = ArrayList<Building>()
        val roads = ArrayList<Road>()
        val areas = ArrayList<Area>()

        for (el in elements) {
            val o = el.jsonObject
            val type = o.str("type")
            val id = o["id"]?.jsonPrimitive?.long ?: continue
            val tags = o["tags"]?.jsonObject ?: JsonObject(emptyMap())
            when (type) {
                "way" -> {
                    val geom = o["geometry"]?.jsonArray ?: continue
                    val pts = geom.mapNotNull { g ->
                        val go = g as? JsonObject ?: return@mapNotNull null
                        val lat = go["lat"]?.jsonPrimitive?.double ?: return@mapNotNull null
                        val lon = go["lon"]?.jsonPrimitive?.double ?: return@mapNotNull null
                        proj.toLocal(lat, lon)
                    }
                    val nodeIds = o["nodes"]?.jsonArray?.map { it.jsonPrimitive.long } ?: emptyList()
                    when {
                        tags.containsKey("building") -> buildingFrom(id, pts, tags)?.let(buildings::add)
                        tags.containsKey("highway") -> {
                            val rc = RoadClass.fromHighwayTag(tags.str("highway") ?: "") ?: continue
                            if (pts.size >= 2) {
                                val ids = if (nodeIds.size == pts.size) nodeIds
                                else pts.indices.map { -(id * 10_000 + it) }
                                roads.add(Road(id, pts, ids, rc, tags.str("name")))
                            }
                        }
                        else -> areaKind(tags)?.let { kind ->
                            val ring = Polygons.normalizeRing(pts)
                            if (ring.size >= 3) areas.add(Area(id, ring, kind, tags.str("name")))
                        }
                    }
                }
                "relation" -> {
                    if (!tags.containsKey("building")) continue
                    val members = o["members"]?.jsonArray ?: continue
                    val outerWays = members.mapNotNull { m ->
                        val mo = m.jsonObject
                        if (mo.str("role") != "outer") return@mapNotNull null
                        mo["geometry"]?.jsonArray?.mapNotNull { g ->
                            val go = g as? JsonObject ?: return@mapNotNull null
                            val lat = go["lat"]?.jsonPrimitive?.double ?: return@mapNotNull null
                            val lon = go["lon"]?.jsonPrimitive?.double ?: return@mapNotNull null
                            proj.toLocal(lat, lon)
                        }
                    }
                    for ((i, ring) in RingAssembler.assemble(outerWays).withIndex()) {
                        buildingFrom(id * 100 + i, ring, tags)?.let(buildings::add)
                    }
                }
            }
        }
        return MapData(origin, radiusMeters, buildings, roads, areas, source)
    }

    private fun areaKind(tags: JsonObject): AreaKind? = when {
        tags.str("natural") == "water" -> AreaKind.WATER
        tags.containsKey("leisure") || tags.containsKey("landuse") -> AreaKind.PARK
        else -> null
    }

    private fun buildingFrom(id: Long, pts: List<Vec2>, tags: JsonObject): Building? {
        val ring = Polygons.normalizeRing(pts)
        if (ring.size < 3 || kotlin.math.abs(Polygons.signedArea(ring)) < 4.0) return null
        val levels = tags.str("building:levels")?.let { parseNumber(it) }
        val minLevel = tags.str("building:min_level")?.let { parseNumber(it) }
        val roofLevels = tags.str("roof:levels")?.let { parseNumber(it) } ?: 0.0
        val kind = tags.str("building") ?: "yes"
        val height = tags.str("height")?.let { parseLength(it) }
            ?: levels?.let { (it + roofLevels) * DEFAULT_LEVEL_HEIGHT }
            ?: defaultHeight(kind, id)
        val minHeight = tags.str("min_height")?.let { parseLength(it) }
            ?: minLevel?.let { it * DEFAULT_LEVEL_HEIGHT } ?: 0.0
        if (height <= minHeight) return null
        val street = tags.str("addr:street")
        val number = tags.str("addr:housenumber")
        val address = when {
            street != null && number != null -> "$number $street"
            street != null -> street
            else -> null
        }
        return Building(
            id = id,
            outline = ring,
            height = height.coerceIn(2.5, 600.0),
            minHeight = minHeight,
            name = tags.str("name"),
            kind = kind,
            address = address,
            levels = levels?.toInt(),
        )
    }

    /** Deterministic, plausible default heights when OSM has no height data. */
    fun defaultHeight(kind: String, id: Long): Double {
        val jitter = ((id * 2654435761L) ushr 16 and 0xFF).toDouble() / 255.0
        return when (kind) {
            "house", "detached", "semidetached_house", "bungalow", "terrace" -> 6.0 + jitter * 3
            "garage", "garages", "shed", "carport", "hut", "roof" -> 3.0 + jitter
            "apartments", "residential" -> 12.0 + jitter * 9
            "commercial", "office", "retail", "hotel" -> 14.0 + jitter * 12
            "industrial", "warehouse" -> 8.0 + jitter * 4
            "church", "cathedral" -> 18.0 + jitter * 8
            else -> 8.0 + jitter * 6
        }
    }

    /** Parses "12", "12.5 m", "12,5", "40'", "40 ft". Returns metres. */
    fun parseLength(s: String): Double? {
        val t = s.trim().lowercase(Locale.US)
        val n = parseNumber(t) ?: return null
        return if (t.endsWith("ft") || t.endsWith("'")) n * 0.3048 else n
    }

    fun parseNumber(s: String): Double? {
        val m = Regex("""-?\d+([.,]\d+)?""").find(s) ?: return null
        return m.value.replace(',', '.').toDoubleOrNull()
    }

    private fun JsonObject.str(k: String): String? = this[k]?.jsonPrimitive?.contentOrNull
}

/** Joins open way segments (multipolygon members) into closed rings by matching endpoints. */
object RingAssembler {
    fun assemble(segments: List<List<Vec2>>, tol: Double = 0.1): List<List<Vec2>> {
        val pending = segments.filter { it.size >= 2 }.map { it.toMutableList() }.toMutableList()
        val rings = ArrayList<List<Vec2>>()
        while (pending.isNotEmpty()) {
            val ring = pending.removeAt(0)
            var progress = true
            while (ring.first().distanceTo(ring.last()) > tol && progress) {
                progress = false
                val it = pending.iterator()
                while (it.hasNext()) {
                    val s = it.next()
                    when {
                        ring.last().distanceTo(s.first()) <= tol -> { ring.addAll(s.drop(1)); it.remove(); progress = true }
                        ring.last().distanceTo(s.last()) <= tol -> { ring.addAll(s.reversed().drop(1)); it.remove(); progress = true }
                        ring.first().distanceTo(s.last()) <= tol -> { ring.addAll(0, s.dropLast(1)); it.remove(); progress = true }
                        ring.first().distanceTo(s.first()) <= tol -> { ring.addAll(0, s.reversed().dropLast(1)); it.remove(); progress = true }
                    }
                    if (progress) break
                }
            }
            if (ring.first().distanceTo(ring.last()) <= tol) {
                val norm = Polygons.normalizeRing(ring)
                if (norm.size >= 3) rings.add(norm)
            }
        }
        return rings
    }
}

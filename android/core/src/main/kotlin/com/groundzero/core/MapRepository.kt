package com.groundzero.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.Locale

/**
 * Fetches OSM geometry from Overpass with mirror fallback and an on-disk cache keyed by a
 * ~100 m grid cell + radius, so re-opening the app in the same place is instant and offline-safe.
 */
class MapRepository(
    private val cacheDir: File?,
    private val userAgent: String = "GroundZero-AR/1.0",
    private val endpointsOverride: List<String>? = null,
) {
    private val endpoints get() = endpointsOverride ?: OverpassQuery.ENDPOINTS
    class FetchException(msg: String, cause: Throwable? = null) : Exception(msg, cause)

    fun load(center: LatLon, radius: Int, allowCache: Boolean = true): MapData {
        // Snap the query origin so cache keys are stable while the player wiggles around.
        val snapped = LatLon(
            Math.round(center.lat * 1000.0) / 1000.0,
            Math.round(center.lon * 1000.0) / 1000.0,
        )
        val key = String.format(Locale.US, "osm_%.3f_%.3f_%d.json", snapped.lat, snapped.lon, radius)
        val cacheFile = cacheDir?.let { File(it, key) }
        if (allowCache && cacheFile != null && cacheFile.exists() &&
            System.currentTimeMillis() - cacheFile.lastModified() < CACHE_MAX_AGE_MS
        ) {
            runCatching { return OsmParser.parse(cacheFile.readText(), snapped, radius.toDouble(), "OpenStreetMap (cached)") }
        }
        val query = OverpassQuery.build(snapped, radius)
        var last: Throwable? = null
        for (ep in endpoints) {
            try {
                val text = post(ep, query)
                val data = OsmParser.parse(text, snapped, radius.toDouble())
                cacheFile?.let { f -> runCatching { f.parentFile?.mkdirs(); f.writeText(text) } }
                return data
            } catch (t: Throwable) {
                last = t
            }
        }
        // Stale cache beats nothing.
        if (cacheFile != null && cacheFile.exists()) {
            runCatching { return OsmParser.parse(cacheFile.readText(), snapped, radius.toDouble(), "OpenStreetMap (offline cache)") }
        }
        throw FetchException("All Overpass endpoints failed: ${last?.message}", last)
    }

    private fun post(endpoint: String, query: String): String {
        val conn = java.net.URI(endpoint).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val body = "data=" + URLEncoder.encode(query, "UTF-8")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code != 200) throw FetchException("HTTP $code from $endpoint")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val CACHE_MAX_AGE_MS = 7L * 24 * 3600 * 1000
    }
}

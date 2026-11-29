package com.groundzero.core

import java.net.HttpURLConnection
import java.net.URI

/** Tiny blocking HTTP helper shared by the geocoder, router and AI backends. */
object Http {
    data class Response(val code: Int, val body: String)

    var userAgent = "GroundZero-AR/1.0"

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 20_000): Response =
        request("GET", url, null, null, headers, timeoutMs).let { Response(it.first, String(it.second)) }

    fun postJson(url: String, json: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 90_000): Response =
        request("POST", url, json.toByteArray(), "application/json", headers, timeoutMs).let { Response(it.first, String(it.second)) }

    fun postJsonBytes(url: String, json: String, headers: Map<String, String> = emptyMap()): Pair<Int, ByteArray> =
        request("POST", url, json.toByteArray(), "application/json", headers, 60_000)

    private fun request(
        method: String, url: String, body: ByteArray?, contentType: String?,
        headers: Map<String, String>, timeoutMs: Int,
    ): Pair<Int, ByteArray> {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                contentType?.let { conn.setRequestProperty("Content-Type", it) }
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            return code to (stream?.use { it.readBytes() } ?: ByteArray(0))
        } finally {
            conn.disconnect()
        }
    }
}

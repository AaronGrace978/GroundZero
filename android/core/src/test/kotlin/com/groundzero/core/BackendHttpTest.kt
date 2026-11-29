package com.groundzero.core

import com.groundzero.core.ai.AnthropicBackend
import com.groundzero.core.ai.ChatMessage
import com.groundzero.core.ai.OllamaBackend
import com.groundzero.core.ai.OpenAiBackend
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exercises each provider backend against a local mock server: request shape + response parsing. */
class BackendHttpTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val requests = ArrayList<Triple<String, Map<String, String>, String>>()
    private val responses = HashMap<String, String>()
    private val base get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }
            synchronized(requests) { requests += Triple("${ex.requestMethod} ${ex.requestURI.path}", headers, body) }
            val resp = responses[ex.requestURI.path] ?: "{}"
            ex.responseHeaders.add("Content-Type", "application/json")
            val bytes = resp.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest fun stop() = server.stop(0)

    @Test fun anthropicSdkRequestAndModels() {
        responses["/v1/messages"] = """{"id":"msg_1","type":"message","role":"assistant","model":"claude-opus-5-5",
            "content":[{"type":"text","text":"{\"say\":\"Hello\",\"action\":null}"}],
            "stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":5}}"""
        responses["/v1/models"] = """{"data":[{"type":"model","id":"claude-opus-5-5","display_name":"Claude Opus 5.5","created_at":"2026-10-01T00:00:00Z"},
            {"type":"model","id":"claude-haiku-5-5","display_name":"Claude Haiku 5.5","created_at":"2026-10-15T00:00:00Z"}],
            "has_more":false,"first_id":"claude-opus-5-5","last_id":"claude-haiku-5-5"}"""
        val b = AnthropicBackend("sk-ant-api03-test", base)
        val out = b.chat("claude-opus-5-5", "SYS", listOf(ChatMessage("user", "hi", "QUJD")))
        assertEquals("""{"say":"Hello","action":null}""", out)
        val (line, headers, body) = requests.first { it.first == "POST /v1/messages" }
        assertTrue(line.isNotEmpty())
        // The SDK owns the auth header (x-api-key or Authorization: Bearer depending on version).
        assertTrue(headers["x-api-key"] == "sk-ant-api03-test" || headers["authorization"] == "Bearer sk-ant-api03-test", headers.toString())
        assertTrue("server-side-fallback-2026-07-01" in (headers["anthropic-beta"] ?: ""), headers.toString())
        assertTrue("\"fallbacks\":\"default\"" in body, body)
        assertTrue("\"effort\":\"low\"" in body, body)
        assertTrue("\"model\":\"claude-opus-5-5\"" in body, body)
        assertTrue("\"type\":\"image\"" in body && "\"media_type\":\"image/jpeg\"" in body, body)
        assertTrue("\"system\":\"SYS\"" in body, body)

        val models = b.listModels()
        assertEquals(listOf("claude-haiku-5-5", "claude-opus-5-5"), models.map { it.id })
    }

    @Test fun anthropicNoFallbackForOlderModels() {
        responses["/v1/messages"] = """{"id":"m","type":"message","role":"assistant","model":"claude-haiku-5-5",
            "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":1}}"""
        AnthropicBackend("k", base).chat("claude-haiku-5-5", "S", listOf(ChatMessage("user", "x")))
        val body = requests.last().third
        assertTrue("fallbacks" !in body, body)
    }

    @Test fun openAiAndOllama() {
        responses["/v1/chat/completions"] = """{"choices":[{"message":{"role":"assistant","content":"hey"}}]}"""
        val oa = OpenAiBackend("ok", "$base/v1").chat("gpt-5", "S", listOf(ChatMessage("user", "look", "QUJD")))
        assertEquals("hey", oa)
        val (_, h, body) = requests.last()
        assertEquals("Bearer ok", h["authorization"])
        assertTrue("data:image/jpeg;base64,QUJD" in body && "max_completion_tokens" in body, body)

        responses["/api/chat"] = """{"message":{"role":"assistant","content":"hola"}}"""
        assertEquals("hola", OllamaBackend("ol", base).chat("qwen3-vl:235b", "S", listOf(ChatMessage("user", "x", "QUJD"))))
        assertTrue("\"images\":[\"QUJD\"]" in requests.last().third)
        assertTrue("\"stream\":false" in requests.last().third)
    }
}

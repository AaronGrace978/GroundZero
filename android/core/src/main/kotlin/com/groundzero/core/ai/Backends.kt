package com.groundzero.core.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.messages.Base64ImageSource
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.ImageBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.models.ModelListParams
import com.groundzero.core.Http
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration

object Backends {
    fun create(provider: AiProvider, apiKey: String): ChatBackend = when (provider) {
        AiProvider.ANTHROPIC -> AnthropicBackend(apiKey)
        AiProvider.OPENAI -> OpenAiBackend(apiKey)
        AiProvider.OLLAMA -> OllamaBackend(apiKey)
    }
}

/** Claude via the official Anthropic Java SDK. */
class AnthropicBackend(apiKey: String, baseUrl: String? = null) : ChatBackend {
    override val provider = AiProvider.ANTHROPIC

    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofSeconds(90))
        .apply { if (baseUrl != null) baseUrl(baseUrl) }
        .build()

    override fun listModels(): List<ModelInfo> = wrap {
        client.models().list(ModelListParams.builder().limit(100L).build()).autoPager()
            .map { m -> ModelInfo(m.id(), m.displayName(), m.createdAt().toEpochSecond()) }
            .toList()
            .sortedByDescending { it.createdEpochSec }
    }

    override fun chat(model: String, system: String, messages: List<ChatMessage>): String = wrap {
        val builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(16000L)
            .system(system)
            // Spoken one-to-three-sentence replies: low effort keeps the voice responsive.
            .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
        for (m in messages) {
            val blocks = ArrayList<ContentBlockParam>()
            m.imageJpegBase64?.let { b64 ->
                blocks += ContentBlockParam.ofImage(
                    ImageBlockParam.builder()
                        .source(Base64ImageSource.builder().data(b64).mediaType(Base64ImageSource.MediaType.IMAGE_JPEG).build())
                        .build()
                )
            }
            blocks += ContentBlockParam.ofText(TextBlockParam.builder().text(m.text).build())
            builder.addMessage(
                if (m.role == "assistant") MessageParam.ofAssistantOfContentBlockParams(blocks)
                else MessageParam.ofUserOfContentBlockParams(blocks)
            )
        }
        if (supportsServerFallback(model)) {
            // Server-side refusal fallback: if a safety classifier declines, the API re-runs the
            // request on a suitable fallback model within the same call.
            builder.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
            builder.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        val response = client.messages().create(builder.build())
        if (response.stopReason().orElse(null) == StopReason.REFUSAL) {
            return@wrap """{"say": "I can't help with that one.", "action": null}"""
        }
        response.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("\n")
    }

    private fun supportsServerFallback(model: String) =
        model in setOf("claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1")

    private inline fun <T> wrap(block: () -> T): T = try {
        block()
    } catch (e: UnauthorizedException) {
        throw AiException("Anthropic rejected the API key", e)
    } catch (e: RateLimitException) {
        throw AiException("Anthropic rate limit reached, try again shortly", e)
    } catch (e: AnthropicServiceException) {
        throw AiException("Anthropic error ${e.statusCode()}: ${e.message}", e)
    } catch (e: AiException) {
        throw e
    } catch (e: Exception) {
        throw AiException("Anthropic request failed: ${e.message}", e)
    }
}

/** OpenAI Chat Completions over HTTP. */
class OpenAiBackend(private val apiKey: String, private val base: String = "https://api.openai.com/v1") : ChatBackend {
    override val provider = AiProvider.OPENAI
    private val json = Json { ignoreUnknownKeys = true }
    private fun auth() = mapOf("Authorization" to "Bearer $apiKey")

    override fun listModels(): List<ModelInfo> = ModelCatalog.parseOpenAi(Http.get("$base/models", auth()).requireOk("OpenAI"))

    override fun chat(model: String, system: String, messages: List<ChatMessage>): String {
        val body = buildJsonObject {
            put("model", model)
            put("max_completion_tokens", 2000)
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                for (m in messages) add(buildJsonObject {
                    put("role", m.role)
                    if (m.imageJpegBase64 == null) put("content", m.text) else putJsonArray("content") {
                        add(buildJsonObject { put("type", "text"); put("text", m.text) })
                        add(buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") { put("url", "data:image/jpeg;base64,${m.imageJpegBase64}") }
                        })
                    }
                })
            }
        }
        val text = Http.postJson("$base/chat/completions", body.toString(), auth()).requireOk("OpenAI")
        val choice = json.parseToJsonElement(text).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw AiException("OpenAI returned no choices")
        return choice["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull ?: ""
    }

    /** Optional premium voice: returns MP3 bytes. */
    fun speech(text: String, voice: String = "shimmer"): ByteArray {
        val body = buildJsonObject {
            put("model", "gpt-4o-mini-tts")
            put("voice", voice)
            put("input", text)
            put("instructions", "Calm, warm, softly confident female AI companion. Unhurried pace, gentle and clear, like a trusted guide.")
            put("response_format", "mp3")
        }
        val r = Http.postJsonBytes("$base/audio/speech", body.toString(), auth())
        if (r.first !in 200..299) throw AiException("OpenAI voice error ${r.first}")
        return r.second
    }
}

/** Ollama Cloud (ollama.com) native API. */
class OllamaBackend(private val apiKey: String, private val base: String = "https://ollama.com") : ChatBackend {
    override val provider = AiProvider.OLLAMA
    private val json = Json { ignoreUnknownKeys = true }
    private fun auth() = mapOf("Authorization" to "Bearer $apiKey")

    override fun listModels(): List<ModelInfo> = ModelCatalog.parseOllama(Http.get("$base/api/tags", auth()).requireOk("Ollama"))

    override fun chat(model: String, system: String, messages: List<ChatMessage>): String {
        val body = buildJsonObject {
            put("model", model)
            put("stream", false)
            putJsonArray("messages") {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                for (m in messages) add(buildJsonObject {
                    put("role", m.role)
                    put("content", m.text)
                    m.imageJpegBase64?.let { img -> put("images", buildJsonArray { add(img) }) }
                })
            }
        }
        val text = Http.postJson("$base/api/chat", body.toString(), auth()).requireOk("Ollama")
        return json.parseToJsonElement(text).jsonObject["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: throw AiException("Ollama returned no message")
    }
}

private fun Http.Response.requireOk(who: String): String {
    if (code == 401 || code == 403) throw AiException("$who rejected the API key")
    if (code == 429) throw AiException("$who rate limit reached, try again shortly")
    if (code !in 200..299) throw AiException("$who error $code: ${body.take(200)}")
    return body
}


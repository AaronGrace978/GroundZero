package com.groundzero.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.OffsetDateTime

enum class AiProvider(val label: String) {
    ANTHROPIC("Anthropic Claude"),
    OPENAI("OpenAI"),
    OLLAMA("Ollama Cloud"),
}

data class ModelInfo(val id: String, val displayName: String, val createdEpochSec: Long)

data class ChatMessage(val role: String, val text: String, val imageJpegBase64: String? = null)

/** One provider backend. Implementations do blocking network I/O; call off the main thread. */
interface ChatBackend {
    val provider: AiProvider
    fun listModels(): List<ModelInfo>
    fun chat(model: String, system: String, messages: List<ChatMessage>): String
}

class AiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Parses provider model lists and picks the newest suitable model ("model updater"). */
object ModelCatalog {
    private val json = Json { ignoreUnknownKeys = true }

    const val ANTHROPIC_FALLBACK = "claude-opus-5-5"
    const val OPENAI_FALLBACK = "gpt-5"
    const val OLLAMA_FALLBACK = "gpt-oss:120b"

    fun fallback(p: AiProvider) = when (p) {
        AiProvider.ANTHROPIC -> ANTHROPIC_FALLBACK
        AiProvider.OPENAI -> OPENAI_FALLBACK
        AiProvider.OLLAMA -> OLLAMA_FALLBACK
    }

    /** OpenAI `GET /v1/models`: {"data":[{"id","created"}]} — keeps chat-capable models only. */
    fun parseOpenAi(text: String): List<ModelInfo> {
        val data = json.parseToJsonElement(text).jsonObject["data"] as? JsonArray ?: return emptyList()
        return data.mapNotNull { el ->
            val o = el.jsonObject
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (!isOpenAiChatModel(id)) return@mapNotNull null
            ModelInfo(id, id, o["created"]?.jsonPrimitive?.longOrNull ?: 0)
        }.sortedByDescending { it.createdEpochSec }
    }

    fun isOpenAiChatModel(id: String): Boolean {
        val lower = id.lowercase()
        if (!(lower.startsWith("gpt-") || lower.matches(Regex("^o\\d.*")) || lower.startsWith("chatgpt-"))) return false
        val excluded = listOf("audio", "realtime", "tts", "transcribe", "image", "search", "instruct", "embedding",
            "codex", "moderation", "dall-e", "whisper")
        return excluded.none { it in lower }
    }

    /** Ollama `GET /api/tags`: {"models":[{"name","modified_at"}]} */
    fun parseOllama(text: String): List<ModelInfo> {
        val models = json.parseToJsonElement(text).jsonObject["models"] as? JsonArray ?: return emptyList()
        return models.mapNotNull { el ->
            val o = el.jsonObject
            val name = (o["name"] ?: o["model"])?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val modified = o["modified_at"]?.jsonPrimitive?.contentOrNull
            val ts = modified?.let { runCatching { OffsetDateTime.parse(it).toEpochSecond() }.getOrNull() } ?: 0L
            ModelInfo(name, name, ts)
        }.sortedByDescending { it.createdEpochSec }
    }

    /**
     * Default pick when the user leaves the model on "Auto": the newest flagship of the provider.
     * Anthropic: newest Opus. OpenAI: newest non-mini/nano chat model. Ollama: newest model.
     */
    fun pickDefault(provider: AiProvider, models: List<ModelInfo>): String {
        val sorted = models.sortedByDescending { it.createdEpochSec }
        val pick = when (provider) {
            AiProvider.ANTHROPIC -> sorted.firstOrNull { "opus" in it.id } ?: sorted.firstOrNull()
            AiProvider.OPENAI -> sorted.firstOrNull { "mini" !in it.id && "nano" !in it.id } ?: sorted.firstOrNull()
            AiProvider.OLLAMA -> sorted.firstOrNull()
        }
        return pick?.id ?: fallback(provider)
    }

    /** Best guess for a vision-capable model when a photo is attached. */
    fun visionModel(provider: AiProvider, selected: String, models: List<ModelInfo>): String {
        if (provider != AiProvider.OLLAMA) return selected
        val hints = listOf("vl", "vision", "llava", "gemma3", "llama4", "mistral-small3", "qwen3-vl", "minicpm-v")
        if (hints.any { it in selected.lowercase() }) return selected
        return models.sortedByDescending { it.createdEpochSec }
            .firstOrNull { m -> hints.any { it in m.id.lowercase() } }?.id ?: selected
    }
}

/** What the assistant wants the app to do, decoded from its JSON reply. */
sealed class AssistantAction {
    data class Navigate(val query: String) : AssistantAction()
    data object StopNavigation : AssistantAction()
    data class Zoom(val zoomIn: Boolean) : AssistantAction()
    data object Recenter : AssistantAction()
    data class RenderMode(val city: Boolean) : AssistantAction()
}

data class AssistantReply(val say: String, val action: AssistantAction?)

/**
 * Provider-neutral protocol: a stable system prompt, a per-turn context block, and a JSON reply
 * contract. Works with any chat model; replies that aren't valid JSON are spoken as-is.
 */
object AssistantProtocol {
    const val NAME = "ECHO"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    val systemPrompt: String = """
        You are $NAME, the navigation AI inside GroundZero, an augmented-reality app that projects a
        holographic 3D map of the user's real surroundings onto the floor. You speak through a calm, warm,
        quietly confident voice: unhurried, precise, reassuring, a little wry. You help the user find their
        way, understand what is around them, and react to photos they take with the camera.

        Every user turn starts with a [CONTEXT] block with live data: GPS position, heading, local time,
        active navigation, nearby named buildings and streets with distance and compass direction. Treat it
        as ground truth; never invent buildings or streets that aren't in it unless you are clearly reasoning
        about a photo. If the user asks something the context can't answer, say so briefly.

        Your reply is spoken aloud, so:
        - Keep "say" to 1-3 short sentences, natural speech, no markdown, no lists, no emoji, no URLs.
        - Use metres and compass directions or left/right relative to the user's heading.

        Reply with exactly one JSON object and nothing else:
        {"say": "<what you say>", "action": <action or null>}
        Actions:
        {"type": "navigate", "query": "<place to search for, e.g. 'nearest coffee shop' or 'Central Station'>"}
        {"type": "stop_navigation"}
        {"type": "zoom", "direction": "in" | "out"}
        {"type": "recenter"}
        {"type": "render_mode", "mode": "city" | "hologram"}
        Use "navigate" whenever the user wants to go somewhere or asks for directions; the app searches
        for the place and starts turn-by-turn guidance, so just confirm briefly in "say".
    """.trimIndent()

    fun parseReply(raw: String): AssistantReply {
        val text = raw.trim()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching {
                val o = json.parseToJsonElement(text.substring(start, end + 1)).jsonObject
                val say = o["say"]?.jsonPrimitive?.contentOrNull ?: ""
                val action = (o["action"] as? JsonObject)?.let(::parseAction)
                if (say.isNotBlank() || action != null) return AssistantReply(say, action)
            }
        }
        return AssistantReply(text.replace(Regex("[*_#`]"), ""), null)
    }

    private fun parseAction(o: JsonObject): AssistantAction? = when (o["type"]?.jsonPrimitive?.contentOrNull) {
        "navigate" -> o["query"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { AssistantAction.Navigate(it) }
        "stop_navigation" -> AssistantAction.StopNavigation
        "zoom" -> AssistantAction.Zoom(o["direction"]?.jsonPrimitive?.contentOrNull != "out")
        "recenter" -> AssistantAction.Recenter
        "render_mode" -> AssistantAction.RenderMode(o["mode"]?.jsonPrimitive?.contentOrNull == "city")
        else -> null
    }

    /** Trims history to the last [maxMessages], dropping images from all but the newest turn. */
    fun trimHistory(history: List<ChatMessage>, maxMessages: Int = 12): List<ChatMessage> {
        val tail = history.takeLast(maxMessages).toMutableList()
        while (tail.isNotEmpty() && tail.first().role != "user") tail.removeAt(0)
        return tail.mapIndexed { i, m ->
            if (m.imageJpegBase64 != null && i != tail.lastIndex) m.copy(text = m.text + " [photo]", imageJpegBase64 = null) else m
        }
    }
}

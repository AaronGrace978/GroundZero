package com.groundzero.app.ai

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.groundzero.core.Angles
import com.groundzero.core.MapScene
import com.groundzero.core.Navigator
import com.groundzero.core.Picker
import com.groundzero.core.ai.AiProvider
import com.groundzero.core.ai.AssistantProtocol
import com.groundzero.core.ai.AssistantReply
import com.groundzero.core.ai.Backends
import com.groundzero.core.ai.ChatMessage
import com.groundzero.core.ai.ModelCatalog
import com.groundzero.core.ai.ModelInfo
import com.groundzero.core.ai.OpenAiBackend
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2

/** App preferences; API keys live in an encrypted store (Android Keystore-backed). */
class AppSettings(context: Context) {
    private val plain: SharedPreferences = context.getSharedPreferences("groundzero", Context.MODE_PRIVATE)
    private val secure: SharedPreferences = runCatching {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, "groundzero_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse { plain }

    var provider: AiProvider
        get() = runCatching { AiProvider.valueOf(plain.getString("ai.provider", "ANTHROPIC")!!) }.getOrDefault(AiProvider.ANTHROPIC)
        set(v) = plain.edit().putString("ai.provider", v.name).apply()

    fun apiKey(p: AiProvider): String = secure.getString("key.${p.name}", "") ?: ""
    fun setApiKey(p: AiProvider, key: String) = secure.edit().putString("key.${p.name}", key.trim()).apply()

    /** "auto" = newest model from the updater. */
    fun model(p: AiProvider): String = plain.getString("model.${p.name}", "auto") ?: "auto"
    fun setModel(p: AiProvider, m: String) = plain.edit().putString("model.${p.name}", m).apply()

    fun cachedModels(p: AiProvider): List<ModelInfo> =
        (plain.getString("models.${p.name}", "") ?: "").split('\n').filter { it.isNotBlank() }.mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size == 3) ModelInfo(parts[0], parts[1], parts[2].toLongOrNull() ?: 0) else null
        }

    fun storeModels(p: AiProvider, models: List<ModelInfo>) = plain.edit()
        .putString("models.${p.name}", models.joinToString("\n") { "${it.id}\t${it.displayName}\t${it.createdEpochSec}" })
        .putLong("models.${p.name}.at", System.currentTimeMillis())
        .apply()

    fun modelsAge(p: AiProvider): Long = System.currentTimeMillis() - plain.getLong("models.${p.name}.at", 0)

    var voiceEnabled: Boolean
        get() = plain.getBoolean("voice", true); set(v) = plain.edit().putBoolean("voice", v).apply()
    var premiumVoice: Boolean
        get() = plain.getBoolean("voice.premium", false); set(v) = plain.edit().putBoolean("voice.premium", v).apply()
    var soundsEnabled: Boolean
        get() = plain.getBoolean("sfx", true); set(v) = plain.edit().putBoolean("sfx", v).apply()
    var humEnabled: Boolean
        get() = plain.getBoolean("sfx.hum", true); set(v) = plain.edit().putBoolean("sfx.hum", v).apply()
    var cityMode: Boolean
        get() = plain.getBoolean("render.city", false); set(v) = plain.edit().putBoolean("render.city", v).apply()
}

/**
 * ECHO: the navigation AI. Keeps the conversation, injects live map context each turn, resolves
 * the model ("auto" = newest via the model updater) and talks to the configured provider.
 */
class Echo(private val settings: AppSettings) {
    private val history = ArrayList<ChatMessage>()

    fun isConfigured() = settings.apiKey(settings.provider).isNotBlank()

    /** Model updater: refreshes the provider's model list if older than [maxAgeMs]. Blocking. */
    fun refreshModels(p: AiProvider = settings.provider, maxAgeMs: Long = 24 * 3600_000L, force: Boolean = false): List<ModelInfo> {
        val key = settings.apiKey(p)
        if (key.isBlank()) return settings.cachedModels(p)
        if (!force && settings.modelsAge(p) < maxAgeMs && settings.cachedModels(p).isNotEmpty()) return settings.cachedModels(p)
        val models = Backends.create(p, key).listModels()
        if (models.isNotEmpty()) settings.storeModels(p, models)
        return models
    }

    fun resolvedModel(p: AiProvider = settings.provider): String {
        val chosen = settings.model(p)
        return if (chosen == "auto") ModelCatalog.pickDefault(p, settings.cachedModels(p)) else chosen
    }

    /** One conversational turn. Blocking; run off the main thread. */
    fun ask(userText: String, context: String, imageJpegBase64: String? = null): AssistantReply {
        val p = settings.provider
        val backend = Backends.create(p, settings.apiKey(p))
        runCatching { refreshModels(p) }
        var model = resolvedModel(p)
        if (imageJpegBase64 != null) model = ModelCatalog.visionModel(p, model, settings.cachedModels(p))
        history += ChatMessage("user", "$context\n\n$userText", imageJpegBase64)
        val raw = backend.chat(model, AssistantProtocol.systemPrompt, AssistantProtocol.trimHistory(history))
        val reply = AssistantProtocol.parseReply(raw)
        // Store a compact version of the user turn (context blocks are large and change every turn).
        history[history.lastIndex] = ChatMessage("user", userText, imageJpegBase64)
        history += ChatMessage("assistant", raw.trim())
        while (history.size > 24) history.removeAt(0)
        return reply
    }

    fun premiumSpeech(): ((String) -> ByteArray)? {
        val key = settings.apiKey(AiProvider.OPENAI)
        if (!settings.premiumVoice || key.isBlank()) return null
        val backend = OpenAiBackend(key)
        return { text -> backend.speech(text) }
    }

    companion object {
        /** Live context block injected at the start of every user turn. */
        fun buildContext(scene: MapScene, navigator: Navigator?): String = synchronized(scene) {
            val d = scene.data ?: return@synchronized "[CONTEXT]\nNo map data loaded yet.\n[/CONTEXT]"
            val ll = d.projection.toLatLon(scene.player)
            val headingDeg = (Math.toDegrees(scene.playerHeading) + 360) % 360
            val sb = StringBuilder("[CONTEXT]\n")
            sb.append(String.format(Locale.US, "Position: %.5f, %.5f (±%.0f m). Heading: %.0f° (%s).\n",
                ll.lat, ll.lon, if (scene.playerAccuracy.isNaN()) 10.0 else scene.playerAccuracy, headingDeg,
                Angles.degToCompass(headingDeg)))
            sb.append("Local time: ").append(SimpleDateFormat("EEE HH:mm", Locale.US).format(Date())).append(". ")
            sb.append("Map source: ${d.source}.\n")
            if (navigator != null) {
                val step = navigator.currentStep
                sb.append(String.format(Locale.US, "Navigation: to %s, %.0f m remaining", navigator.route.destinationName, navigator.remaining))
                if (step != null && !navigator.distanceToNext.isNaN()) {
                    sb.append(String.format(Locale.US, "; next: %s in %.0f m", step.instruction, navigator.distanceToNext))
                }
                sb.append(".\n")
            } else if (scene.waypoint != null) {
                sb.append("Waypoint: ${scene.waypointLabel}.\n")
            }
            scene.selectedBuilding?.let { b ->
                sb.append("Selected: ${scene.describe(b)} (${b.kind}, ${b.levels?.let { "$it floors, " } ?: ""}${b.height.toInt()} m tall).\n")
            }
            val p = scene.player
            fun dir(dx: Double, dy: Double): String {
                val bearing = (Math.toDegrees(atan2(dx, dy)) + 360) % 360
                val rel = ((bearing - headingDeg + 540) % 360) - 180
                val side = when {
                    kotlin.math.abs(rel) < 30 -> "ahead"
                    kotlin.math.abs(rel) > 150 -> "behind"
                    rel > 0 -> "on the right"
                    else -> "on the left"
                }
                return "${Angles.degToCompass(bearing)}, $side"
            }
            val named = d.buildings.asSequence()
                .filter { it.name != null }
                .map { it to it.centroid.distanceTo(p) }
                .filter { it.second < 600 }
                .sortedBy { it.second }.take(12).toList()
            if (named.isNotEmpty()) {
                sb.append("Nearby places:\n")
                for ((b, dist) in named) {
                    val c = b.centroid
                    sb.append(String.format(Locale.US, "- %s (%s%s) %.0f m %s\n", b.name, b.kind,
                        b.levels?.let { ", $it floors" } ?: "", dist, dir(c.x - p.x, c.y - p.y)))
                }
            }
            val streets = LinkedHashMap<String, Double>()
            for (r in d.roads) {
                val n = r.name ?: continue
                for (i in 1 until r.points.size) {
                    val q = Picker.closestOnSegment(p, r.points[i - 1], r.points[i])
                    val dist = q.distanceTo(p)
                    if (dist < 250 && dist < (streets[n] ?: Double.MAX_VALUE)) streets[n] = dist
                }
            }
            if (streets.isNotEmpty()) {
                sb.append("Streets: ")
                sb.append(streets.entries.sortedBy { it.value }.take(8).joinToString("; ") { (n, dist) -> "$n ${dist.toInt()} m" })
                sb.append(".\n")
            }
            sb.append("[/CONTEXT]")
            sb.toString()
        }
    }
}

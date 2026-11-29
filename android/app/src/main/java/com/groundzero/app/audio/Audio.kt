package com.groundzero.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.groundzero.app.R
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/** Synthesized UI sound effects (see tools/sfx/generate.py) plus the ambient hologram hum. */
class SoundFx(context: Context) {
    enum class Sfx(val res: Int) {
        BOOT(R.raw.sfx_boot), SCAN(R.raw.sfx_scan), DEPLOY(R.raw.sfx_deploy), SELECT(R.raw.sfx_select),
        WAYPOINT(R.raw.sfx_waypoint), ROUTE(R.raw.sfx_route), TURN(R.raw.sfx_turn), ARRIVE(R.raw.sfx_arrive),
        ERROR(R.raw.sfx_error), LISTEN(R.raw.sfx_listen), THINKING(R.raw.sfx_thinking), REPLY(R.raw.sfx_reply),
        SHUTTER(R.raw.sfx_shutter), HUM(R.raw.sfx_hum),
    }

    private val pool = SoundPool.Builder()
        .setMaxStreams(6)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        ).build()
    private val ids = HashMap<Sfx, Int>()
    private val loaded = HashSet<Int>()
    private var humStream = 0
    private var wantHum = false
    private var humVolume = 0.35f

    var enabled = true
        set(v) { field = v; if (!v) stopHum() }
    var humEnabled = true
        set(v) { field = v; if (!v) stopHum() else if (wantHum) startHum() }

    init {
        pool.setOnLoadCompleteListener { _, id, status ->
            if (status == 0) loaded += id
            if (id == ids[Sfx.HUM] && wantHum) startHum()
        }
        for (s in Sfx.entries) ids[s] = pool.load(context, s.res, 1)
    }

    fun play(s: Sfx, volume: Float = 0.9f) {
        if (!enabled) return
        val id = ids[s] ?: return
        if (id in loaded) pool.play(id, volume, volume, 1, 0, 1f)
    }

    fun startHum() {
        wantHum = true
        if (!enabled || !humEnabled || humStream != 0) return
        val id = ids[Sfx.HUM] ?: return
        if (id in loaded) humStream = pool.play(id, humVolume, humVolume, 0, -1, 1f)
    }

    fun stopHum() {
        if (humStream != 0) pool.stop(humStream)
        humStream = 0
    }

    /** Lowers the hum while the voice is speaking. */
    fun duck(ducked: Boolean) {
        val v = if (ducked) humVolume * 0.3f else humVolume
        if (humStream != 0) pool.setVolume(humStream, v, v)
    }

    fun release() = pool.release()
}

/**
 * ECHO's voice. System TTS tuned calm (slightly lower pitch, unhurried rate) with a preference for
 * high-quality female voices; optionally an OpenAI neural voice when the user enables it.
 */
class VoiceOut(private val context: Context, private val onSpeaking: (Boolean) -> Unit) {
    private var tts: TextToSpeech? = null
    private var ready = false
    private val io = Executors.newSingleThreadExecutor()
    private var player: MediaPlayer? = null

    var enabled = true
    /** When set, speech goes through this synthesizer (returns MP3 bytes) and falls back to system TTS. */
    var premium: ((String) -> ByteArray)? = null

    init {
        tts = TextToSpeech(context) { status ->
            val t = tts ?: return@TextToSpeech
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            t.language = Locale.US
            pickVoice(t)?.let { t.voice = it }
            t.setPitch(0.96f)
            t.setSpeechRate(0.93f)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = onSpeaking(true)
                override fun onDone(id: String?) = onSpeaking(false)
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) = onSpeaking(false)
            })
            ready = true
        }
    }

    private fun pickVoice(t: TextToSpeech): Voice? {
        val voices = runCatching { t.voices }.getOrNull() ?: return null
        val english = voices.filter { it.locale.language == "en" && !it.isNetworkConnectionRequired }
        // Google's female en-US voices use these codes; prefer high quality.
        val femaleHints = listOf("female", "tpf", "sfg", "iob", "iog", "tpc", "cxx")
        return english.sortedWith(compareByDescending<Voice> { v -> femaleHints.any { it in v.name.lowercase() } }
            .thenByDescending { it.quality }
            .thenByDescending { it.locale.country == "US" })
            .firstOrNull()
    }

    fun speak(text: String, interrupt: Boolean = false) {
        if (!enabled || text.isBlank()) return
        val prem = premium
        if (prem != null) {
            io.execute {
                val ok = runCatching {
                    val bytes = prem(text)
                    val f = File.createTempFile("echo", ".mp3", context.cacheDir)
                    f.writeBytes(bytes)
                    android.os.Handler(context.mainLooper).post { playFile(f, interrupt) }
                }.isSuccess
                if (!ok) android.os.Handler(context.mainLooper).post { systemSpeak(text, interrupt) }
            }
            return
        }
        systemSpeak(text, interrupt)
    }

    private fun systemSpeak(text: String, interrupt: Boolean) {
        val t = tts ?: return
        if (!ready) return
        t.speak(text, if (interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "echo-${System.nanoTime()}")
    }

    private fun playFile(f: File, interrupt: Boolean) {
        if (interrupt) stop()
        val mp = MediaPlayer()
        mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        mp.setDataSource(f.absolutePath)
        mp.setOnCompletionListener { onSpeaking(false); it.release(); f.delete(); if (player === it) player = null }
        mp.setOnPreparedListener { onSpeaking(true); it.start() }
        mp.prepareAsync()
        player = mp
    }

    fun stop() {
        tts?.stop()
        player?.runCatching { stop(); release() }
        player = null
        onSpeaking(false)
    }

    fun shutdown() {
        stop()
        tts?.shutdown()
        io.shutdown()
    }
}

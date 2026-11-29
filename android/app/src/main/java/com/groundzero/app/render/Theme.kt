package com.groundzero.app.render

/** Hologram palettes. Colours are linear-ish RGB used directly by the additive shaders. */
enum class HoloTheme(val label: String, val primary: FloatArray, val accent: FloatArray, val uiPrimary: Int, val uiAccent: Int) {
    EMBER("EMBER", floatArrayOf(1.0f, 0.50f, 0.10f), floatArrayOf(0.20f, 0.85f, 1.0f), 0xFFFF8C1A.toInt(), 0xFF36E2FF.toInt()),
    GLACIER("GLACIER", floatArrayOf(0.20f, 0.80f, 1.0f), floatArrayOf(1.0f, 0.55f, 0.12f), 0xFF36E2FF.toInt(), 0xFFFF8C1A.toInt()),
    CRIMSON("CRIMSON", floatArrayOf(1.0f, 0.16f, 0.12f), floatArrayOf(1.0f, 0.92f, 0.85f), 0xFFFF3B2F.toInt(), 0xFFFFEDE0.toInt());

    fun next(): HoloTheme = entries[(ordinal + 1) % entries.size]
}

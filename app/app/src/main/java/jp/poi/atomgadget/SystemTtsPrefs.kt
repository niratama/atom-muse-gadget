package jp.poi.atomgadget

import kotlin.math.abs

/**
 * System (Google) TTS tuning (0.17.1, record 55): voice
 * selection among the engine's Japanese voices, pitch and
 * speech rate. Pure JVM; covered by test-system-tts.sh.
 *
 * The spike trials (VOICEVOX RTF~4, sanoTTS alphabet drops,
 * Marmalade/Kokoro choppy on the P23) left the stock Google
 * TTS as the only realtime option, so tuning it is the
 * practical path. Values are stepped presets picked from
 * a full-screen selection list (0.18.10; originally cycled
 * by tapping the settings rows) — no sliders on a 240px
 * screen.
 */
object SystemTtsPrefs {
    /** Pitch presets (1.0 = engine default). */
    val PITCH_STEPS = listOf(0.7f, 0.85f, 1.0f, 1.15f, 1.3f)

    /** Speech-rate presets (1.0 = engine default). */
    val RATE_STEPS = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.25f, 1.4f)

    const val DEFAULT_PITCH = 1.0f
    const val DEFAULT_RATE = 1.0f

    /** Snap an arbitrary stored value to the nearest preset. */
    fun normalizePitch(value: Float): Float = snap(value, PITCH_STEPS)
    fun normalizeRate(value: Float): Float = snap(value, RATE_STEPS)

    fun nextPitch(current: Float): Float = next(current, PITCH_STEPS)
    fun nextRate(current: Float): Float = next(current, RATE_STEPS)

    private fun snap(value: Float, steps: List<Float>): Float {
        // !isFinite covers NaN and both infinities
        // (record 83 low): +Infinity used to snap to the
        // minimum step via NaN distances in minByOrNull.
        if (!value.isFinite() || value <= 0f) return 1.0f
        return steps.minByOrNull { abs(it - value) } ?: 1.0f
    }

    private fun next(current: Float, steps: List<Float>): Float {
        val snapped = snap(current, steps)
        val i = steps.indexOf(snapped)
        return steps[(i + 1) % steps.size]
    }

    /** "1.00×" style label for a preset value. */
    fun labelFor(value: Float): String =
        String.format(java.util.Locale.US, "%.2f×", value)

    /**
     * Voice options: engine-default (null) plus the
     * Japanese voice names the engine reported, sorted for
     * a stable order. A stored name the engine no longer
     * offers resolves to default instead of sticking.
     */
    fun voiceOptions(jaVoiceNames: List<String>): List<String?> =
        listOf<String?>(null) + jaVoiceNames.distinct().sorted()

    fun resolveVoice(stored: String?, jaVoiceNames: List<String>): String? =
        if (stored.isNullOrEmpty()) null
        else jaVoiceNames.firstOrNull { it == stored }

    /** How to apply the stored voice choice to an engine. */
    enum class VoiceAction {
        /** setVoice(the stored voice). */
        NAMED,
        /**
         * Re-apply the engine default voice (or the
         * Japanese language when the engine reports no
         * default voice).
         */
        DEFAULT
    }

    /**
     * Record 83 #13-1: choosing 「既定」 (stored null)
     * after a named voice must actively restore the
     * default; merely skipping setVoice left the
     * previous voice installed until service restart.
     * A stored voice the engine no longer offers takes
     * the same default path instead of sticking.
     */
    fun voiceAction(
        stored: String?, jaVoiceNames: List<String>
    ): VoiceAction =
        if (resolveVoice(stored, jaVoiceNames) != null) {
            VoiceAction.NAMED
        } else {
            VoiceAction.DEFAULT
        }

    fun nextVoice(current: String?, jaVoiceNames: List<String>): String? {
        val options = voiceOptions(jaVoiceNames)
        val resolved = resolveVoice(current, jaVoiceNames)
        val i = options.indexOf(resolved)
        return options[(i + 1) % options.size]
    }

    /**
     * Short display label: Google voice names look like
     * "ja-jp-x-jac-lstm-embedded" / "ja-JP-language"; show the
     * distinguishing tail, keep the full name in logs/prefs.
     */
    fun voiceLabel(name: String?): String {
        if (name.isNullOrEmpty()) return "既定"
        val tail = name
            .removePrefix("ja-jp-x-")
            .removePrefix("ja-JP-")
            .removePrefix("ja-jp-")
        return if (tail.length <= 18) tail else tail.take(18) + "…"
    }
}

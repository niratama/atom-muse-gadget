package jp.poi.atomgadget

/**
 * VOICEVOX spike pure logic (record 53): engine/speaker
 * prefs, WAV header parse, RTF. No Android imports so the
 * JVM test (test-voicevox.sh) can cover it.
 * Credit: VOICEVOX:猫使アル / VOICEVOX:猫使ビィ.
 */
object VoicevoxPrefs {
    const val ENGINE_SYSTEM = "system"
    const val ENGINE_VOICEVOX = "voicevox"

    /** (styleId, label) — 13.vvm metas: アル おちつき=56, ビィ おちつき=59. */
    val SPEAKERS = listOf(
        56 to "猫使アル（おちつき）",
        59 to "猫使ビィ（おちつき）"
    )

    fun normalizeEngine(v: String?): String =
        if (v == ENGINE_VOICEVOX) ENGINE_VOICEVOX else ENGINE_SYSTEM

    fun normalizeStyleId(v: Int): Int =
        if (SPEAKERS.any { it.first == v }) v else SPEAKERS[0].first

    fun nextStyleId(v: Int): Int {
        val i = SPEAKERS.indexOfFirst { it.first == v }
        return SPEAKERS[(i + 1).mod(SPEAKERS.size)].first
    }

    fun labelFor(styleId: Int): String =
        SPEAKERS.firstOrNull { it.first == styleId }?.second
            ?: SPEAKERS[0].second

    /** RTF = synthesis time / audio duration; <1 is realtime. */
    fun rtf(synthMs: Long, audioMs: Long): Double =
        if (audioMs <= 0) Double.NaN else synthMs.toDouble() / audioMs
}

/** Minimal RIFF/WAV header parse (VOICEVOX returns WAV bytes). */
object WavInfo {
    data class Info(
        val sampleRate: Int, val channels: Int, val bitsPerSample: Int,
        val dataOffset: Int, val dataBytes: Int
    ) {
        val durationMs: Long
            get() {
                val bytesPerSec =
                    sampleRate.toLong() * channels * (bitsPerSample / 8)
                return if (bytesPerSec <= 0) 0
                else dataBytes * 1000L / bytesPerSec
            }
    }

    fun parse(wav: ByteArray): Info? {
        if (wav.size < 44) return null
        fun tag(off: Int) = String(wav, off, 4, Charsets.US_ASCII)
        fun u32(off: Int): Long =
            (wav[off].toLong() and 0xff) or
                ((wav[off + 1].toLong() and 0xff) shl 8) or
                ((wav[off + 2].toLong() and 0xff) shl 16) or
                ((wav[off + 3].toLong() and 0xff) shl 24)
        fun u16(off: Int): Int =
            (wav[off].toInt() and 0xff) or ((wav[off + 1].toInt() and 0xff) shl 8)
        if (tag(0) != "RIFF" || tag(8) != "WAVE") return null
        var off = 12
        var rate = 0; var ch = 0; var bits = 0
        while (off + 8 <= wav.size) {
            val size = u32(off + 4).toInt()
            when (tag(off)) {
                "fmt " -> {
                    ch = u16(off + 10); rate = u32(off + 12).toInt()
                    bits = u16(off + 22)
                }
                "data" -> {
                    if (rate <= 0 || ch <= 0 || bits <= 0) return null
                    val avail = wav.size - (off + 8)
                    return Info(rate, ch, bits, off + 8, minOf(size, avail))
                }
            }
            if (size < 0) return null
            off += 8 + size + (size and 1)
        }
        return null
    }
}


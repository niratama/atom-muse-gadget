package jp.poi.atomgadget

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure PCM generation for toggle-feedback beeps (0.11.3).
 *
 * ToneGenerator (STREAM_MUSIC, volume 40) was inaudible in the
 * earphones on device, so beeps are now sine tones rendered
 * into PCM16 and played via AudioTrack at ~0.5 full scale.
 * A short linear fade in/out avoids click transients.
 */
object BeepTone {
    const val SAMPLE_RATE = 44100
    /** ~0.5 full scale. */
    const val AMPLITUDE = 16384
    const val FADE_MS = 10

    enum class Kind(val label: String, val segments: List<Pair<Int, Int>>) {
        // (frequency Hz, duration ms); 0 Hz = silence gap.
        START("start", listOf(880 to 150)),
        STOP("stop", listOf(660 to 120, 0 to 80, 660 to 120)),
        NACK("nack", listOf(220 to 250)),
        // Badge sound fallback (0.20.23 rising
        // two-tone; since 0.20.45 the system default
        // notification sound is primary and this is
        // only the no-default/failure fallback).
        BADGE("badge", listOf(1046 to 120, 0 to 60, 1568 to 160)),
    }

    /**
     * Render one beep kind to mono PCM16 samples.
     * [sampleRate] is 44.1 kHz normally; during SCO
     * the downlink is 8 kHz mono (0.20.27, record
     * 130), so the beep is rendered at that rate.
     */
    fun render(
        kind: Kind, sampleRate: Int = SAMPLE_RATE
    ): ShortArray {
        var total = 0
        for ((_, ms) in kind.segments) total += sampleRate * ms / 1000
        val out = ShortArray(total)
        var pos = 0
        for ((freq, ms) in kind.segments) {
            val n = sampleRate * ms / 1000
            if (freq > 0) {
                val fade = min(sampleRate * FADE_MS / 1000, n / 2)
                for (i in 0 until n) {
                    val env = when {
                        fade <= 0 -> 1.0
                        i < fade -> i.toDouble() / fade
                        i >= n - fade -> (n - 1 - i).toDouble() / fade
                        else -> 1.0
                    }
                    val v = sin(2.0 * PI * freq * i / sampleRate) *
                        AMPLITUDE * env
                    out[pos + i] = v.toInt().toShort()
                }
            }
            pos += n
        }
        return out
    }
}

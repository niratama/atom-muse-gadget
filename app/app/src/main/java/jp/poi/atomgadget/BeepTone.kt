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
    }

    /** Render one beep kind to mono PCM16 samples. */
    fun render(kind: Kind): ShortArray {
        var total = 0
        for ((_, ms) in kind.segments) total += SAMPLE_RATE * ms / 1000
        val out = ShortArray(total)
        var pos = 0
        for ((freq, ms) in kind.segments) {
            val n = SAMPLE_RATE * ms / 1000
            if (freq > 0) {
                val fade = min(SAMPLE_RATE * FADE_MS / 1000, n / 2)
                for (i in 0 until n) {
                    val env = when {
                        fade <= 0 -> 1.0
                        i < fade -> i.toDouble() / fade
                        i >= n - fade -> (n - 1 - i).toDouble() / fade
                        else -> 1.0
                    }
                    val v = sin(2.0 * PI * freq * i / SAMPLE_RATE) *
                        AMPLITUDE * env
                    out[pos + i] = v.toInt().toShort()
                }
            }
            pos += n
        }
        return out
    }
}

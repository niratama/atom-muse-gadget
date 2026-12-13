package jp.poi.atomgadget

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Recording level metering (0.11.1): pure PCM16 level math so
 * the meter and the end-of-turn log line are unit-testable.
 * Written by the capture thread, read after it joins.
 */
class LevelStats {
    var peak = 0
        private set
    var samples = 0L
        private set
    var chunks = 0
        private set
    var silentChunks = 0
        private set
    var clippedSamples = 0L
        private set
    private var sumSquares = 0.0

    /** Fold one chunk in; returns the chunk peak (for the meter). */
    fun add(buf: ShortArray, count: Int): Int {
        var chunkPeak = 0
        for (i in 0 until count) {
            val v = buf[i].toInt()
            val a = if (v < 0) -v else v
            if (a > chunkPeak) chunkPeak = a
            if (a >= CLIP_THRESHOLD) clippedSamples++
            sumSquares += v.toDouble() * v.toDouble()
        }
        if (chunkPeak > peak) peak = chunkPeak
        samples += count
        chunks++
        if (chunkPeak < SILENCE_PEAK) silentChunks++
        return chunkPeak
    }

    val rms: Int
        get() = if (samples == 0L) 0
        else sqrt(sumSquares / samples).toInt()

    val silentPct: Int
        get() = if (chunks == 0) 0 else silentChunks * 100 / chunks

    /** Log fragment: peak/rms/silent/clipped for one turn. */
    fun summary(): String =
        "peak=$peak rms=$rms silentChunks=$silentPct% " +
            "clipped=$clippedSamples"

    companion object {
        /** Chunk peak below this counts as silent (~-42 dBFS). */
        const val SILENCE_PEAK = 256
        const val CLIP_THRESHOLD = 32760

        /**
         * Meter fraction 0..1 on a -60..0 dBFS scale, so quiet
         * speech still moves the bar (linear would pin it left).
         */
        fun meterFraction(peak: Int): Float {
            if (peak <= 0) return 0f
            val db = 20.0 * log10(peak / 32768.0)
            return ((db + 60.0) / 60.0).coerceIn(0.0, 1.0).toFloat()
        }
    }
}

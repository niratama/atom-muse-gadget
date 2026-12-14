package jp.poi.atomgadget

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File

/** JNI entry points; see app/src/main/cpp/sanotts_jni.c. */
object SanottsNative {
    init {
        System.loadLibrary("sanotts")
    }

    interface PcmSink {
        /** Return false to stop synthesis (user interrupt). */
        fun onPcm(pcm: ShortArray): Boolean
    }

    /** 0 = failed, 1 = kana only, 2 = kanji ready. */
    external fun nativeInit(modelPath: String, dictPath: String): Int

    /**
     * One segment. Returns [status, synthMs, samples,
     * firstChunkMs]; status 1 ok / 0 failed / -1 stopped.
     * synthMs excludes sink (playback) time.
     */
    external fun nativeSynth(text: String, sink: PcmSink): LongArray

    external fun nativeLastError(): String
}

/**
 * sanoTTS-jp engine (record 54, spike): extracts the int8
 * weights (654KB) + kanji dictionary (13.7MB) from assets
 * to filesDir on first use, mmaps them in native code, and
 * streams 22,050Hz mono PCM chunks to an AudioTrack as
 * they are synthesized. Blocking: call from a worker
 * thread; [stop] interrupts from any thread.
 */
class SanottsEngine(
    private val context: Context,
    private val log: (String) -> Unit
) {
    @Volatile private var stopRequested = false
    @Volatile private var track: AudioTrack? = null
    private var initState = 0 // 0 unknown, 1 kana, 2 kanji, -1 failed

    fun stop() {
        stopRequested = true
        try { track?.pause() } catch (e: Exception) { /* ignore */ }
        try { track?.flush() } catch (e: Exception) { /* ignore */ }
    }

    private fun extractAsset(name: String, dst: File): Boolean {
        if (dst.isFile && dst.length() > 0) return true
        return try {
            dst.parentFile?.mkdirs()
            val tmp = File(dst.parentFile, dst.name + ".tmp")
            context.assets.open(name).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            tmp.renameTo(dst)
        } catch (e: Exception) {
            log("sanotts: extract $name failed: ${e.message}")
            false
        }
    }

    @Synchronized
    private fun ensureInit(): Boolean {
        if (initState != 0) return initState > 0
        val t0 = System.currentTimeMillis()
        val dir = File(context.filesDir, "sanotts")
        val model = File(dir, "model.bin")
        val dict = File(dir, "dict.bin")
        val ok = extractAsset("sanotts/model.bin", model) &&
            extractAsset("sanotts/dict.bin", dict)
        initState = if (!ok) {
            -1
        } else {
            try {
                SanottsNative.nativeInit(model.absolutePath, dict.absolutePath)
                    .let { if (it == 0) -1 else it }
            } catch (t: Throwable) {
                log("sanotts: nativeInit threw: ${t.message}")
                -1
            }
        }
        log(
            "sanotts: init state=$initState " +
                "(${System.currentTimeMillis() - t0}ms" +
                (if (initState < 0) ", err=${runCatching { SanottsNative.nativeLastError() }.getOrNull()}" else "") +
                ")"
        )
        return initState > 0
    }

    /** Speak [text]; blocks until done/stopped. */
    fun speak(text: String): Boolean {
        stopRequested = false
        if (!ensureInit()) return false
        val segments = SanottsPrefs.splitSentences(text)
        if (segments.isEmpty()) return false

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val at = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, SAMPLE_RATE)) // ~0.5s
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        track = at
        totalFrames = 0
        var anySpoken = false
        try {
            at.play()
            for ((i, seg) in segments.withIndex()) {
                if (stopRequested) break
                val r = SanottsNative.nativeSynth(seg, object : SanottsNative.PcmSink {
                    override fun onPcm(pcm: ShortArray): Boolean {
                        if (stopRequested) return false
                        var off = 0
                        while (off < pcm.size && !stopRequested) {
                            val w = at.write(pcm, off, pcm.size - off)
                            if (w <= 0) return false
                            off += w
                            totalFrames += w
                        }
                        return !stopRequested
                    }
                })
                val audioMs = r[2] * 1000 / SAMPLE_RATE
                val rtf = if (audioMs > 0) r[1].toDouble() / audioMs else 0.0
                log(
                    "sanotts: seg ${i + 1}/${segments.size} status=${r[0]} " +
                        "synth=${r[1]}ms audio=${audioMs}ms " +
                        "rtf=${"%.3f".format(rtf)} first=${r[3]}ms " +
                        "len=${seg.length}" +
                        (if (r[0] == 0L) " err=${SanottsNative.nativeLastError()}" else "")
                )
                if (r[0] == 1L) anySpoken = true
                if (r[0] == -1L) break
            }
            // Let the tail play out unless interrupted.
            if (!stopRequested) {
                // playbackHeadPosition is in frames.
                val deadline = System.currentTimeMillis() + 30_000
                while (!stopRequested &&
                    at.playbackHeadPosition < totalFrames &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(50)
                }
            }
        } catch (t: Throwable) {
            log("sanotts: speak threw: ${t.message}")
        } finally {
            try { at.stop() } catch (e: Exception) { /* ignore */ }
            at.release()
            if (track === at) track = null
        }
        return anySpoken
    }

    // Frames written to the current track (tail wait above).
    @Volatile private var totalFrames = 0

    companion object {
        const val SAMPLE_RATE = 22050
    }
}

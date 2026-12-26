package jp.poi.atomgadget

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import java.util.concurrent.atomic.AtomicLong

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
     * One segment as standard UTF-8 bytes (record 83 #3:
     * a String would arrive as JNI Modified UTF-8, whose
     * CESU-8 surrogate pairs for emoji / extension kanji
     * the native core rejects as invalid UTF-8). Returns
     * [status, synthMs, samples, firstChunkMs]; status
     * 1 ok / 0 failed / -1 stopped. synthMs excludes sink
     * (playback) time.
     */
    external fun nativeSynth(text: ByteArray, sink: PcmSink): LongArray

    external fun nativeLastError(): String
}

/**
 * sanoTTS-jp engine (record 54, spike): extracts the int8
 * weights (654KB) + kanji dictionary (13.7MB) from assets
 * to filesDir on first use, mmaps them in native code, and
 * streams 22,050Hz mono PCM chunks to an AudioTrack as
 * they are synthesized. Blocking: call from a worker
 * thread; [stop] interrupts from any thread.
 *
 * Concurrency (record 83 #1): the native core keeps state
 * in statics, so utterances must run one at a time —
 * GadgetRuntime submits them to a single-thread executor.
 * Each utterance carries the [generation] token captured
 * when it was submitted; [stop] advances the generation,
 * so an utterance still queued behind (or unwinding from)
 * an interrupted one sees a stale token and aborts instead
 * of resetting a shared stop flag and reviving the old
 * utterance. The JNI shim additionally serializes native
 * calls with a mutex as a defensive second line.
 */
class SanottsEngine(
    private val context: Context,
    private val log: (String) -> Unit
) {
    private val generation = AtomicLong(0)

    // Guards [track]: registration, stop()'s pause/flush and
    // the final null+release are atomic against each other,
    // so stop() can never touch a released AudioTrack.
    private val trackLock = Any()
    private var track: AudioTrack? = null
    private var initState = 0 // 0 unknown, 1 kana, 2 kanji, -1 failed

    /** Token for an utterance submitted now; see class doc. */
    fun currentGeneration(): Long = generation.get()

    private fun isStale(gen: Long): Boolean = generation.get() != gen

    /** Interrupt the current utterance (and any queued one
     *  submitted before this call). */
    fun stop() {
        synchronized(trackLock) {
            // Advance inside trackLock: speak() registers its
            // track under the same lock after re-checking the
            // token, so either stop() sees that track and
            // pauses/flushes it, or speak() sees the stale
            // token and never starts playback.
            generation.incrementAndGet()
            try { track?.pause() } catch (e: Exception) { /* ignore */ }
            try { track?.flush() } catch (e: Exception) { /* ignore */ }
        }
    }

    /**
     * Extract [name] to [dst] unless the existing copy
     * is provably the bundled asset (record 83 low):
     * the asset is hashed (streamed, once per process
     * init) and compared with the stamp written at the
     * last extraction, so a model/dictionary swap in a
     * new APK re-extracts instead of silently keeping
     * the old files. A failed extraction deletes its
     * .tmp (up to 13.7 MB) instead of leaving it behind.
     */
    private fun extractAsset(name: String, dst: File): Boolean {
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        val stampFile = File(dst.parentFile, dst.name + ".sha256")
        return try {
            dst.parentFile?.mkdirs()
            val digest = java.security.MessageDigest
                .getInstance("SHA-256")
            var assetLength = 0L
            context.assets.open(name).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    assetLength += n
                }
            }
            val assetHash = digest.digest()
                .joinToString("") { "%02x".format(it) }
            val stamp = try {
                if (stampFile.isFile) {
                    stampFile.readText().trim()
                } else null
            } catch (e: Exception) {
                null
            }
            if (dst.isFile && SanottsPrefs.assetCurrent(
                    dst.length(), assetLength, stamp, assetHash
                )
            ) {
                return true
            }
            context.assets.open(name).use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            if (!tmp.renameTo(dst)) {
                // Cross-filesystem or a stale dst in the
                // way: replace explicitly.
                dst.delete()
                if (!tmp.renameTo(dst)) {
                    log("sanotts: extract $name rename failed")
                    return false
                }
            }
            try {
                stampFile.writeText(assetHash)
            } catch (e: Exception) {
                // Stamp unwritten: next init re-extracts,
                // which is safe, just slower.
                log("sanotts: stamp write failed: ${e.message}")
            }
            true
        } catch (e: Exception) {
            log("sanotts: extract $name failed: ${e.message}")
            false
        } finally {
            // Never leave a (possibly 13.7 MB) .tmp behind.
            try {
                if (tmp.exists()) tmp.delete()
            } catch (e: Exception) { /* ignore */ }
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

    /**
     * Speak [text] for generation [gen] (captured via
     * [currentGeneration] at submit time); blocks until
     * done/stopped. A stale [gen] — [stop] ran after this
     * utterance was submitted — aborts before speaking.
     */
    fun speak(
        text: String, gen: Long, alarmUsage: Boolean = false,
        preferredDevice: android.media.AudioDeviceInfo? = null
    ): Boolean {
        if (isStale(gen)) return false
        if (!ensureInit()) return false
        if (isStale(gen)) return false
        val segments = SanottsPrefs.splitSentences(text)
        if (segments.isEmpty()) return false

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val at = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    // Alarm label speech uses USAGE_ALARM
                    // (record 83 #15) so media volume 0
                    // cannot silence it; replies stay media.
                    .setUsage(
                        if (alarmUsage) {
                            AudioAttributes.USAGE_ALARM
                        } else {
                            AudioAttributes.USAGE_MEDIA
                        }
                    )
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
        // Register atomically against stop() (see there): if
        // the token went stale while the track was built,
        // drop it without ever playing.
        synchronized(trackLock) {
            if (isStale(gen)) {
                at.release()
                return false
            }
            track = at
        }
        var totalFrames = 0
        var anySpoken = false
        var drained = false
        try {
            // Pin to the BT earphone when the caller
            // found one (0.20.23, record 126) so replies
            // cannot fall back to the loudspeaker.
            if (preferredDevice != null) {
                val ok = try {
                    at.setPreferredDevice(preferredDevice)
                } catch (e: Exception) { false }
                log(
                    "sanotts: pin bt-a2dp ok=$ok routed=" +
                        (at.routedDevice?.type?.toString()
                            ?: "null")
                )
            }
            at.play()
            for ((i, seg) in segments.withIndex()) {
                if (isStale(gen)) break
                val r = SanottsNative.nativeSynth(
                    seg.toByteArray(Charsets.UTF_8),
                    object : SanottsNative.PcmSink {
                        override fun onPcm(pcm: ShortArray): Boolean {
                            if (isStale(gen)) return false
                            var off = 0
                            while (off < pcm.size && !isStale(gen)) {
                                val w = at.write(pcm, off, pcm.size - off)
                                if (w <= 0) return false
                                off += w
                                totalFrames += w
                            }
                            return !isStale(gen)
                        }
                    }
                )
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
            // MODE_STREAM only starts draining a sub-buffer
            // utterance (< ~500ms here) once stop() is
            // called, so stop BEFORE waiting (record 83 #2:
            // waiting first hung short utterances for the
            // full timeout, then released them unheard).
            if (!isStale(gen)) {
                try { at.stop() } catch (e: Exception) { /* ignore */ }
                // playbackHeadPosition is in frames. The wait
                // is bounded by the audio length + slack, not
                // a flat 30s.
                val deadline = System.currentTimeMillis() +
                    totalFrames * 1000L / SAMPLE_RATE + 3_000L
                while (!isStale(gen) &&
                    at.playbackHeadPosition < totalFrames &&
                    at.playState != AudioTrack.PLAYSTATE_STOPPED &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(50)
                }
                drained = !isStale(gen)
            }
        } catch (t: Throwable) {
            log("sanotts: speak threw: ${t.message}")
        } finally {
            synchronized(trackLock) {
                // Null before release, under the lock stop()
                // takes: it can never pause/flush this track
                // once release begins (record 83 #1).
                if (track === at) track = null
                if (!drained) {
                    // Interrupted/failed: discard the tail.
                    try { at.pause() } catch (e: Exception) { /* ignore */ }
                    try { at.flush() } catch (e: Exception) { /* ignore */ }
                }
                try { at.stop() } catch (e: Exception) { /* ignore */ }
                at.release()
            }
        }
        return anySpoken
    }

    companion object {
        const val SAMPLE_RATE = 22050
    }
}

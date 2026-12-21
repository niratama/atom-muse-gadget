package jp.poi.atomgadget

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import jp.hiroshiba.voicevoxcore.AccelerationMode
import jp.hiroshiba.voicevoxcore.blocking.Onnxruntime
import jp.hiroshiba.voicevoxcore.blocking.OpenJtalk
import jp.hiroshiba.voicevoxcore.blocking.Synthesizer
import jp.hiroshiba.voicevoxcore.blocking.VoiceModelFile
import java.io.File

/**
 * VOICEVOX core spike (branch voicevox-spike, record 53):
 * on-device Japanese TTS as an alternative to the system
 * engine, to measure synthesis speed (RTF) on the Atom's
 * Helio P23 and hear 猫使アル/ビィ「おちつき」.
 *
 * Binaries (core 0.17.1 AAR, voicevox_onnxruntime 1.23.2,
 * 13.vvm, Open JTalk dict) are fetched by
 * app/fetch-voicevox.sh into app/voicevox/ (gitignored) and
 * packaged by build-manual.sh: .so under lib/arm64-v8a,
 * model+dict as assets, extracted to filesDir on first use.
 * Credit: VOICEVOX:猫使アル / VOICEVOX:猫使ビィ.
 */
/**
 * Blocking VOICEVOX synthesizer + AudioTrack playback.
 * All calls run on the caller's worker thread; [stop]
 * interrupts playback (synthesis itself cannot be cancelled,
 * it is short enough to let finish and discard).
 */
class VoicevoxEngine(
    private val context: Context,
    private val log: (String) -> Unit
) {
    @Volatile private var synthesizer: Synthesizer? = null
    @Volatile private var initFailed = false
    @Volatile private var stopRequested = false
    @Volatile private var track: AudioTrack? = null

    fun stop() {
        stopRequested = true
        try { track?.pause(); track?.flush(); track?.stop() }
        catch (e: Exception) { /* ignore */ }
    }

    private fun ensureInit(): Synthesizer? {
        synthesizer?.let { return it }
        if (initFailed) return null
        val t0 = System.currentTimeMillis()
        return try {
            val dir = File(context.filesDir, "voicevox")
            val dictDir = File(dir, "open_jtalk_dic_utf_8-1.11")
            val vvm = File(dir, "13.vvm")
            extractAsset("voicevox/13.vvm", vvm)
            extractAssetDir("voicevox/dict", dictDir)
            log(
                "voicevox: assets ready " +
                    "(${System.currentTimeMillis() - t0}ms)"
            )
            val ort = Onnxruntime.loadOnce()
                .filename("libvoicevox_onnxruntime.so").perform()
            val synth = Synthesizer.builder(ort, OpenJtalk(dictDir.absolutePath))
                .accelerationMode(AccelerationMode.CPU)
                .cpuNumThreads(4)
                .build()
            synth.loadVoiceModel(VoiceModelFile(vvm.absolutePath)).perform()
            synthesizer = synth
            log(
                "voicevox: ready (init " +
                    "${System.currentTimeMillis() - t0}ms, " +
                    "metas=${synth.metas().joinToString { it.name }})"
            )
            synth
        } catch (e: Throwable) {
            initFailed = true
            log("voicevox: init failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun extractAsset(asset: String, dest: File) {
        if (dest.isFile && dest.length() > 0) return
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        context.assets.open(asset).use { input ->
            tmp.outputStream().use { input.copyTo(it, 256 * 1024) }
        }
        if (!tmp.renameTo(dest)) { tmp.copyTo(dest, overwrite = true); tmp.delete() }
        log("voicevox: extracted $asset (${dest.length()}B)")
    }

    private fun extractAssetDir(assetDir: String, destDir: File) {
        val names = context.assets.list(assetDir) ?: emptyArray()
        for (name in names) extractAsset("$assetDir/$name", File(destDir, name))
    }

    /**
     * Synthesize + play one utterance. Returns true when audio
     * was played (or stop was requested mid-playback).
     */
    fun speak(text: String, styleId: Int): Boolean {
        stopRequested = false
        val synth = ensureInit() ?: return false
        if (stopRequested) return true
        val t0 = System.currentTimeMillis()
        val wav = try {
            synth.tts(text, styleId).perform()
        } catch (e: Throwable) {
            log("voicevox: synthesis failed: ${e.javaClass.simpleName}: ${e.message}")
            return false
        }
        val synthMs = System.currentTimeMillis() - t0
        val info = WavInfo.parse(wav)
        if (info == null) {
            log("voicevox: unparseable WAV (${wav.size}B)")
            return false
        }
        log(
            "voicevox: synth ${synthMs}ms audio ${info.durationMs}ms " +
                "rtf=${"%.2f".format(VoicevoxPrefs.rtf(synthMs, info.durationMs))} " +
                "style=$styleId len=${text.length} " +
                "rate=${info.sampleRate} ch=${info.channels}"
        )
        if (stopRequested) return true
        return play(wav, info)
    }

    private fun play(wav: ByteArray, info: WavInfo.Info): Boolean {
        val channelMask = if (info.channels >= 2)
            AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(
            info.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
        )
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(info.sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, info.dataBytes))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track = t
        return try {
            t.write(wav, info.dataOffset, info.dataBytes)
            t.play()
            val deadline = System.currentTimeMillis() + info.durationMs + 2000
            while (!stopRequested &&
                t.playbackHeadPosition.toLong() * 1000 / info.sampleRate <
                info.durationMs &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(50)
            }
            true
        } catch (e: Exception) {
            log("voicevox: playback failed: ${e.message}")
            false
        } finally {
            try { t.stop() } catch (e: Exception) { /* ignore */ }
            t.release()
            if (track === t) track = null
        }
    }
}

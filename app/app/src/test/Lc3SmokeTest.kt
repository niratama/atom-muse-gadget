package jp.poi.atomgadget

import com.musegadgets.lc3.Lc3
import com.musegadgets.lc3.Lc3Decoder
import com.musegadgets.lc3.Lc3Encoder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.system.exitProcess

/**
 * JVM smoke test for the vendored lc3-kotlin (app/third_party/lc3-kotlin):
 * the exact shape PTT capture uses — 160 samples (10 ms at 16 kHz) in,
 * one LC3_FRAME_BYTES frame out (20 B = 16 kb/s since 0.6.1-m4) —
 * plus determinism and encode/decode roundtrips with audible energy
 * at 40 B (the codec default), 20 B, and 24 B (19.2 kb/s, the
 * proposal's plan B). The codec's bit-exactness against liblc3 is
 * covered by the SDK's own conformance suite (run during the LC3
 * route verification, 019-M2-LC3-PLAN.md §3); this guards the vendored
 * copy against corruption and API drift.
 */
private var checks = 0
private var failures = 0

private fun check(name: String, ok: Boolean) {
    checks++
    if (ok) {
        println("  ok   $name")
    } else {
        failures++
        println("  FAIL $name")
    }
}

fun main() {
    val encoder = Lc3Encoder()
    check("frameSamples is 160 (10 ms at 16 kHz)", encoder.frameSamples == 160)
    check("default frame bytes is 40", Lc3.DEFAULT_FRAME_BYTES == 40)

    // A 440 Hz sine at moderate amplitude, one frame.
    val pcm = ShortArray(160) { i ->
        (sin(2.0 * PI * 440.0 * i / 16000.0) * 8000).toInt().toShort()
    }
    val frame = ByteArray(40)
    encoder.encode(pcm, 0, frame, 0, 40)
    check("encoded frame is 40 bytes", frame.size == 40)
    check("sine frame is not all zero", frame.any { it != 0.toByte() })

    // Determinism: a fresh encoder on the same input, same bytes.
    val frame2 = ByteArray(40)
    Lc3Encoder().encode(pcm, 0, frame2, 0, 40)
    check("fresh encoder is deterministic", frame.contentEquals(frame2))

    // Silence encodes to a different frame than the sine.
    val silence = ByteArray(40)
    Lc3Encoder().encode(ShortArray(160), 0, silence, 0, 40)
    check("silence frame differs from sine frame", !frame.contentEquals(silence))

    // Roundtrip: decode a short sine stream, expect 160 samples/frame
    // and non-trivial energy once the codec settles.
    fun roundtrip(frameBytes: Int): Pair<Int, Double> {
        val enc = Lc3Encoder()
        val dec = Lc3Decoder()
        var energy = 0.0
        var decodedSamples = 0
        for (f in 0 until 20) {
            val chunk = ShortArray(160) { i ->
                (sin(2.0 * PI * 440.0 * (f * 160 + i) / 16000.0) * 8000).toInt().toShort()
            }
            val bytes = ByteArray(frameBytes)
            enc.encode(chunk, 0, bytes, 0, frameBytes)
            val out = dec.decode(bytes)
            decodedSamples += out.size
            if (f >= 10) for (s in out) energy += s.toDouble() * s.toDouble()
        }
        return decodedSamples to energy
    }
    val (samples40, energy40) = roundtrip(40)
    check("decoded 20 frames x 160 samples (40 B)", samples40 == 20 * 160)
    check("decoded sine has energy (40 B)", energy40 > 1_000_000.0)

    // 0.6.1-m4 capture size (20 B = 16 kb/s) and plan B (24 B =
    // 19.2 kb/s): the vendored encoder/decoder must accept both
    // (Lc3.MIN_FRAME_BYTES..MAX_FRAME_BYTES) and keep the sine.
    check("min frame bytes is 20", Lc3.MIN_FRAME_BYTES == 20)
    for (frameBytes in listOf(20, 24)) {
        val frameN = ByteArray(frameBytes)
        Lc3Encoder().encode(pcm, 0, frameN, 0, frameBytes)
        check(
            "encoded $frameBytes B frame is not all zero",
            frameN.any { it != 0.toByte() }
        )
        val (samplesN, energyN) = roundtrip(frameBytes)
        check(
            "decoded 20 frames x 160 samples ($frameBytes B)",
            samplesN == 20 * 160
        )
        check("decoded sine has energy ($frameBytes B)", energyN > 1_000_000.0)
    }

    println("----")
    println("$checks checks, $failures failures")
    if (failures > 0) exitProcess(1)
}

package jp.poi.atomgadget

private var checks = 0
private var failures = 0

private fun check(cond: Boolean, label: String) {
    checks++
    if (!cond) { failures++; println("FAIL: $label") }
}

private fun wav(rate: Int, ch: Int, bits: Int, dataBytes: Int): ByteArray {
    val b = ByteArray(44 + dataBytes)
    fun tag(off: Int, s: String) { s.toByteArray().copyInto(b, off) }
    fun u32(off: Int, v: Int) {
        for (i in 0..3) b[off + i] = (v ushr (8 * i)).toByte()
    }
    fun u16(off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
    }
    tag(0, "RIFF"); u32(4, 36 + dataBytes); tag(8, "WAVE")
    tag(12, "fmt "); u32(16, 16); u16(20, 1); u16(22, ch)
    u32(24, rate); u32(28, rate * ch * bits / 8)
    u16(32, ch * bits / 8); u16(34, bits)
    tag(36, "data"); u32(40, dataBytes)
    return b
}

fun main() {
    check(VoicevoxPrefs.normalizeEngine("voicevox") == "voicevox", "engine vv")
    check(VoicevoxPrefs.normalizeEngine(null) == "system", "engine null")
    check(VoicevoxPrefs.normalizeEngine("x") == "system", "engine junk")
    check(VoicevoxPrefs.normalizeStyleId(56) == 56, "style alu")
    check(VoicevoxPrefs.normalizeStyleId(59) == 59, "style bii")
    check(VoicevoxPrefs.normalizeStyleId(0) == 56, "style junk->alu")
    check(VoicevoxPrefs.nextStyleId(56) == 59, "next alu->bii")
    check(VoicevoxPrefs.nextStyleId(59) == 56, "next bii->alu")
    check(VoicevoxPrefs.labelFor(56).contains("猫使アル"), "label alu")
    check(VoicevoxPrefs.labelFor(59).contains("猫使ビィ"), "label bii")
    check(kotlin.math.abs(VoicevoxPrefs.rtf(500, 1000) - 0.5) < 1e-9, "rtf 0.5")
    check(VoicevoxPrefs.rtf(100, 0).isNaN(), "rtf zero audio")

    val info = WavInfo.parse(wav(24000, 1, 16, 48000))
    check(info != null, "wav parse")
    check(info!!.sampleRate == 24000 && info.channels == 1, "wav fmt")
    check(info.durationMs == 1000L, "wav duration 1s")
    check(info.dataOffset == 44 && info.dataBytes == 48000, "wav data")
    check(WavInfo.parse(ByteArray(10)) == null, "wav short")
    check(WavInfo.parse(ByteArray(100)) == null, "wav junk")

    println("voicevox: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

package jp.poi.atomgadget

// JVM checks for SystemTtsPrefs (0.17.1, record 55).
private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

fun main() {
    // Pitch / rate presets: snap, cycle, wrap.
    check("pitch default", SystemTtsPrefs.normalizePitch(1.0f) == 1.0f)
    check("pitch snap near", SystemTtsPrefs.normalizePitch(0.9f) == 0.85f)
    check("pitch snap low clamp", SystemTtsPrefs.normalizePitch(0.1f) == 0.7f)
    check("pitch snap high clamp", SystemTtsPrefs.normalizePitch(9f) == 1.3f)
    check("pitch nan default",
        SystemTtsPrefs.normalizePitch(Float.NaN) == 1.0f)
    check("pitch next", SystemTtsPrefs.nextPitch(1.0f) == 1.15f)
    check("pitch wrap", SystemTtsPrefs.nextPitch(1.3f) == 0.7f)
    check("rate next", SystemTtsPrefs.nextRate(1.0f) == 1.1f)
    check("rate wrap", SystemTtsPrefs.nextRate(1.4f) == 0.8f)
    check("rate snap", SystemTtsPrefs.normalizeRate(1.2f) == 1.25f)
    check("label", SystemTtsPrefs.labelFor(1.15f) == "1.15×")

    // Voice cycling over engine-reported Japanese voices.
    val voices = listOf(
        "ja-jp-x-jad-lstm-embedded",
        "ja-jp-x-jac-lstm-embedded",
        "ja-JP-language",
        "ja-jp-x-jac-lstm-embedded" // duplicate collapses
    )
    check("options default first",
        SystemTtsPrefs.voiceOptions(voices).first() == null)
    check("options dedup+sorted",
        SystemTtsPrefs.voiceOptions(voices) == listOf(
            null,
            "ja-JP-language",
            "ja-jp-x-jac-lstm-embedded",
            "ja-jp-x-jad-lstm-embedded"
        ))
    check("resolve empty is default",
        SystemTtsPrefs.resolveVoice("", voices) == null)
    check("resolve known",
        SystemTtsPrefs.resolveVoice("ja-JP-language", voices) ==
            "ja-JP-language")
    check("resolve unknown is default",
        SystemTtsPrefs.resolveVoice("ja-jp-x-gone", voices) == null)
    check("next from default",
        SystemTtsPrefs.nextVoice(null, voices) == "ja-JP-language")
    check("next wraps to default",
        SystemTtsPrefs.nextVoice("ja-jp-x-jad-lstm-embedded", voices) == null)
    check("next with no voices stays default",
        SystemTtsPrefs.nextVoice(null, emptyList()) == null)
    check("next from unknown starts over",
        SystemTtsPrefs.nextVoice("gone", voices) == "ja-JP-language")

    // Labels.
    check("label default", SystemTtsPrefs.voiceLabel(null) == "既定")
    check("label google tail",
        SystemTtsPrefs.voiceLabel("ja-jp-x-jac-lstm-embedded") ==
            "jac-lstm-embedded")
    check("label language",
        SystemTtsPrefs.voiceLabel("ja-JP-language") == "language")

    println("system-tts: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

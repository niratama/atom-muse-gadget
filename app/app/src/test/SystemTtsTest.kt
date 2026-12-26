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
    // Non-finite (record 83 low): +Infinity snapped to
    // the minimum step before the isFinite guard.
    check("pitch +inf default",
        SystemTtsPrefs.normalizePitch(Float.POSITIVE_INFINITY) == 1.0f)
    check("rate -inf default",
        SystemTtsPrefs.normalizeRate(Float.NEGATIVE_INFINITY) == 1.0f)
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

    // Voice apply action (record 83 #13-1): back to
    // default must actively restore, not skip setVoice.
    check("voiceAction named",
        SystemTtsPrefs.voiceAction("ja-JP-language", voices) ==
            SystemTtsPrefs.VoiceAction.NAMED)
    check("voiceAction default when null",
        SystemTtsPrefs.voiceAction(null, voices) ==
            SystemTtsPrefs.VoiceAction.DEFAULT)
    check("voiceAction default when empty",
        SystemTtsPrefs.voiceAction("", voices) ==
            SystemTtsPrefs.VoiceAction.DEFAULT)
    check("voiceAction default when gone",
        SystemTtsPrefs.voiceAction("ja-jp-x-gone", voices) ==
            SystemTtsPrefs.VoiceAction.DEFAULT)
    check("voiceAction default when no voices",
        SystemTtsPrefs.voiceAction(
            "ja-JP-language", emptyList()
        ) == SystemTtsPrefs.VoiceAction.DEFAULT)

    // Labels.
    check("label default", SystemTtsPrefs.voiceLabel(null) == "既定")
    check("label google tail",
        SystemTtsPrefs.voiceLabel("ja-jp-x-jac-lstm-embedded") ==
            "jac-lstm-embedded")
    check("label language",
        SystemTtsPrefs.voiceLabel("ja-JP-language") == "language")

    // Preferred-engine tracking (issue #1): first
    // observation is the baseline, a change reports
    // once, duplicates stay quiet, switching back and
    // unsetting both count, reset re-baselines.
    val tracker = SystemTtsPrefs.DefaultSynthTracker()
    check("synth baseline is not a change",
        !tracker.observe("com.google.android.tts"))
    check("synth duplicate is not a change",
        !tracker.observe("com.google.android.tts"))
    check("synth switch is a change",
        tracker.observe("jp.poi.chibitts"))
    check("synth switch duplicate quiet",
        !tracker.observe("jp.poi.chibitts"))
    check("synth switch back is a change",
        tracker.observe("com.google.android.tts"))
    check("synth unset is a change", tracker.observe(null))
    check("synth still unset quiet", !tracker.observe(null))
    check("synth set after unset is a change",
        tracker.observe("jp.poi.chibitts"))
    tracker.reset()
    check("synth reset re-baselines",
        !tracker.observe("jp.poi.chibitts"))
    val unsetFirst = SystemTtsPrefs.DefaultSynthTracker()
    check("synth unset baseline quiet", !unsetFirst.observe(null))
    check("synth set from unset baseline",
        unsetFirst.observe("com.google.android.tts"))

    // Init fallback (record 110): a force-stopped
    // preferred engine never calls onInit, so the pick
    // must skip it and take another installed engine.
    check("fallback picks other engine",
        SystemTtsPrefs.pickFallbackEngine(
            listOf("jp.poi.chibitts", "com.google.android.tts"),
            "jp.poi.chibitts"
        ) == "com.google.android.tts")
    check("fallback none when only preferred",
        SystemTtsPrefs.pickFallbackEngine(
            listOf("jp.poi.chibitts"), "jp.poi.chibitts"
        ) == null)
    check("fallback first when preferred unset",
        SystemTtsPrefs.pickFallbackEngine(
            listOf("com.google.android.tts", "jp.poi.chibitts"),
            null
        ) == "com.google.android.tts")
    check("fallback skips empty names",
        SystemTtsPrefs.pickFallbackEngine(
            listOf("", "com.google.android.tts"),
            "jp.poi.chibitts"
        ) == "com.google.android.tts")
    check("fallback none when no engines",
        SystemTtsPrefs.pickFallbackEngine(
            emptyList(), "jp.poi.chibitts"
        ) == null)
    check("init timeout is bounded",
        SystemTtsPrefs.INIT_TIMEOUT_MS in 1_000L..30_000L)

    // Utterance watchdog budget (record 114): 250 ms/char
    // at rate 1.0 + 20 s, clamped to 30..300 s. The old
    // ~7 chars/s + 10 s (90 s cap) cut long chibi-tts
    // replies mid-sentence.
    check("watchdog short floor",
        SystemTtsPrefs.utteranceWatchdogMs(10, 1.0f) == 30_000L)
    check("watchdog empty floor",
        SystemTtsPrefs.utteranceWatchdogMs(0, 1.0f) == 30_000L)
    check("watchdog negative len floor",
        SystemTtsPrefs.utteranceWatchdogMs(-5, 1.0f) == 30_000L)
    check("watchdog 100 chars",
        SystemTtsPrefs.utteranceWatchdogMs(100, 1.0f) == 45_000L)
    check("watchdog max spoken reply",
        SystemTtsPrefs.utteranceWatchdogMs(506, 1.0f) == 146_500L)
    check("watchdog slower rate waits longer",
        SystemTtsPrefs.utteranceWatchdogMs(506, 0.8f) >
            SystemTtsPrefs.utteranceWatchdogMs(506, 1.0f))
    check("watchdog faster rate waits less",
        SystemTtsPrefs.utteranceWatchdogMs(506, 1.4f) <
            SystemTtsPrefs.utteranceWatchdogMs(506, 1.0f))
    check("watchdog slowest max reply inside cap",
        SystemTtsPrefs.utteranceWatchdogMs(506, 0.8f) in
            170_000L..190_000L)
    check("watchdog cap",
        SystemTtsPrefs.utteranceWatchdogMs(100_000, 0.8f) ==
            300_000L)
    check("watchdog bad rate defaults",
        SystemTtsPrefs.utteranceWatchdogMs(100, Float.NaN) ==
            SystemTtsPrefs.utteranceWatchdogMs(100, 1.0f))

    // Manual maintenance (record 121): ja voice extraction,
    // refresh outcome (failure keeps the previous list),
    // status summary and result messages.
    check("ja voice names filter/distinct/sort",
        SystemTtsPrefs.jaVoiceNames(listOf(
            "ja-jp-x-jac" to "ja",
            "en-us-x-sfg" to "en",
            "ja-jp-x-jad" to "ja",
            "ja-jp-x-jac" to "ja",
            "no-locale" to null
        )) == listOf("ja-jp-x-jac", "ja-jp-x-jad"))
    check("ja voice names empty",
        SystemTtsPrefs.jaVoiceNames(emptyList()).isEmpty())
    val refreshOk = SystemTtsPrefs.voiceRefreshOutcome(
        listOf("a", "b", "c"), listOf("a"), previousKnown = true
    )
    check("voice refresh success replaces",
        refreshOk.success && refreshOk.known &&
            refreshOk.names == listOf("a", "b", "c"))
    val refreshEmpty = SystemTtsPrefs.voiceRefreshOutcome(
        emptyList(), listOf("a"), previousKnown = true
    )
    check("voice refresh empty is success",
        refreshEmpty.success && refreshEmpty.known &&
            refreshEmpty.names.isEmpty())
    val refreshFail = SystemTtsPrefs.voiceRefreshOutcome(
        null, listOf("a", "b"), previousKnown = true
    )
    check("voice refresh failure keeps previous",
        !refreshFail.success && refreshFail.known &&
            refreshFail.names == listOf("a", "b"))
    val refreshFailUnknown = SystemTtsPrefs.voiceRefreshOutcome(
        null, emptyList(), previousKnown = false
    )
    check("voice refresh failure stays unknown",
        !refreshFailUnknown.success && !refreshFailUnknown.known)
    check("maintenance summary unbound",
        SystemTtsPrefs.maintenanceSummary(
            null, ready = false, 0, voicesKnown = false
        ) == "未接続")
    check("maintenance summary connecting",
        SystemTtsPrefs.maintenanceSummary(
            "jp.poi.chibitts", ready = false, 0,
            voicesKnown = false
        ) == "接続中…")
    check("maintenance summary ready",
        SystemTtsPrefs.maintenanceSummary(
            "jp.poi.chibitts", ready = true, 3,
            voicesKnown = true
        ) == "jp.poi.chibitts・声3件")
    check("maintenance summary voices unknown",
        SystemTtsPrefs.maintenanceSummary(
            "jp.poi.chibitts", ready = true, 0,
            voicesKnown = false
        ) == "jp.poi.chibitts・声未取得")
    check("reconnect message",
        SystemTtsPrefs.reconnectMessage(
            "jp.poi.chibitts", 3, fallback = false
        ).contains("再接続しました") &&
            SystemTtsPrefs.reconnectMessage(
                "jp.poi.chibitts", 3, fallback = false
            ).contains("声3件"))
    check("reconnect fallback message",
        SystemTtsPrefs.reconnectMessage(
            "com.google.android.tts", 5, fallback = true
        ).contains("優先エンジンが応答しないため"))
    check("voice refresh message success",
        SystemTtsPrefs.voiceRefreshMessage(
            refreshOk, "jp.poi.chibitts"
        ).contains("声3件"))
    check("voice refresh message failure keeps",
        SystemTtsPrefs.voiceRefreshMessage(
            refreshFail, "jp.poi.chibitts"
        ).contains("既存の一覧（声2件）を保持"))

    // Fallback identity + recovery (record 145): the
    // bound fallback must not be reported under the
    // preferred engine's name, and recovery waits while
    // the preferred package is stopped or speech is
    // active, then rebinds at an idle moment.
    check("bound name override wins over preferred",
        SystemTtsPrefs.boundEngineName(
            "com.google.android.tts", "jp.poi.chibitts",
            "jp.poi.chibitts"
        ) == "com.google.android.tts")
    check("bound name preferred when no override",
        SystemTtsPrefs.boundEngineName(
            null, "jp.poi.chibitts", "com.google.android.tts"
        ) == "jp.poi.chibitts")
    check("bound name platform default when unset",
        SystemTtsPrefs.boundEngineName(
            null, null, "com.google.android.tts"
        ) == "com.google.android.tts")
    check("bound name empty override ignored",
        SystemTtsPrefs.boundEngineName(
            "", "jp.poi.chibitts", null
        ) == "jp.poi.chibitts")
    check("fallback recovery waits while stopped",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "jp.poi.chibitts",
            preferredStopped = true, speechIdle = true,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.WAIT)
    check("fallback recovery waits while speaking",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "jp.poi.chibitts",
            preferredStopped = false, speechIdle = false,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.WAIT)
    check("fallback recovery rebinds when launchable+idle",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "jp.poi.chibitts",
            preferredStopped = false, speechIdle = true,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.REBIND)
    check("fallback recovery unknown stopped retries idle",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "jp.poi.chibitts",
            preferredStopped = null, speechIdle = true,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.REBIND)
    check("fallback recovery none when not fallback",
        SystemTtsPrefs.fallbackRecovery(
            null, "jp.poi.chibitts",
            preferredStopped = false, speechIdle = true,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.NONE)
    check("fallback recovery none when preferred changed",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "com.google.android.tts",
            preferredStopped = false, speechIdle = true,
            systemSelected = true
        ) == SystemTtsPrefs.FallbackRecovery.NONE)
    check("fallback recovery none when sano selected",
        SystemTtsPrefs.fallbackRecovery(
            "jp.poi.chibitts", "jp.poi.chibitts",
            preferredStopped = false, speechIdle = true,
            systemSelected = false
        ) == SystemTtsPrefs.FallbackRecovery.NONE)
    check("maintenance summary names fallback actual",
        SystemTtsPrefs.maintenanceSummary(
            "com.google.android.tts", ready = true, 9,
            voicesKnown = true,
            fallbackFor = "jp.poi.chibitts",
            preferredStopped = true
        ).contains("com.google.android.tts（代替）") &&
            SystemTtsPrefs.maintenanceSummary(
                "com.google.android.tts", ready = true, 9,
                voicesKnown = true,
                fallbackFor = "jp.poi.chibitts",
                preferredStopped = true
            ).contains("優先エンジン停止中"))
    check("reconnect fallback stopped guidance",
        SystemTtsPrefs.reconnectMessage(
            "com.google.android.tts", 9, fallback = true,
            preferredStopped = true
        ).contains("アプリを一度開くと自動で戻ります"))
    check("voice refresh fallback names actual engine",
        SystemTtsPrefs.voiceRefreshMessage(
            refreshOk, "com.google.android.tts",
            fallback = true, preferredStopped = true
        ).contains("com.google.android.tts（代替）"))

    println("system-tts: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

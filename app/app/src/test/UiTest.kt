package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // Chat history: cap, order, encode/decode round-trip.
    var turns = emptyList<ChatTurn>()
    for (i in 1..20) {
        turns = ChatHistory.append(turns, ChatTurn(i * 1000L, "reply$i"))
    }
    check("history capped at 16", turns.size == 16)
    check("history keeps newest", turns.first().reply == "reply5" &&
        turns.last().reply == "reply20")
    check("history order oldest first",
        turns.zipWithNext().all { (a, b) -> a.timestampMs < b.timestampMs })

    val tricky = listOf(
        ChatTurn(1000L, "plain"),
        ChatTurn(2000L, "line1\nline2\ttab\\backslash\rCR"),
        ChatTurn(3000L, "日本語の返信 🎧", "ユーザーの発話\n改行"),
        ChatTurn(4000L, "", "")
    )
    val round = ChatHistory.decode(ChatHistory.encode(tricky))
    check("history round-trip", round == tricky)
    check("history decode null", ChatHistory.decode(null).isEmpty())
    check("history decode empty", ChatHistory.decode("").isEmpty())
    check("history decode skips malformed",
        ChatHistory.decode("garbage\n123\t\treply\nxx\t\treply2") ==
            listOf(ChatTurn(123L, "reply")))
    check("history encode caps",
        ChatHistory.decode(ChatHistory.encode(
            (1..30).map { ChatTurn(it.toLong(), "r$it") }
        )).size == 16)
    check("history reply-only default",
        ChatTurn(1L, "x").userText == null)

    // Reply frame size setting.
    check("frame size from pref",
        ReplyFrameSize.fromPref("small") == ReplyFrameSize.SMALL &&
        ReplyFrameSize.fromPref("large") == ReplyFrameSize.LARGE)
    check("frame size default medium",
        ReplyFrameSize.fromPref(null) == ReplyFrameSize.MEDIUM &&
        ReplyFrameSize.fromPref("bogus") == ReplyFrameSize.MEDIUM)
    check("frame size cycle",
        ReplyFrameSize.SMALL.next() == ReplyFrameSize.MEDIUM &&
        ReplyFrameSize.MEDIUM.next() == ReplyFrameSize.LARGE &&
        ReplyFrameSize.LARGE.next() == ReplyFrameSize.SMALL)
    check("frame size grows",
        ReplyFrameSize.SMALL.textSp < ReplyFrameSize.MEDIUM.textSp &&
        ReplyFrameSize.MEDIUM.textSp < ReplyFrameSize.LARGE.textSp &&
        ReplyFrameSize.SMALL.heightFraction <
            ReplyFrameSize.LARGE.heightFraction)

    // Brightness policy.
    check("brightness recording bright",
        UiBrightness.forState(AvatarState.RECORDING, false) == 1.0f)
    check("brightness idle dim",
        UiBrightness.forState(AvatarState.IDLE, false) ==
            UiBrightness.IDLE &&
        UiBrightness.IDLE < UiBrightness.ACTIVE)
    check("brightness dark dim",
        UiBrightness.forState(AvatarState.DARK, false) ==
            UiBrightness.IDLE)
    check("brightness active mid",
        UiBrightness.forState(AvatarState.SPEAKING, false) ==
            UiBrightness.ACTIVE &&
        UiBrightness.forState(AvatarState.WORKING, false) ==
            UiBrightness.ACTIVE)
    check("brightness screensaver darkest",
        UiBrightness.forState(AvatarState.IDLE, true) ==
            UiBrightness.SCREENSAVER &&
        UiBrightness.SCREENSAVER < UiBrightness.IDLE)

    // Screensaver policy.
    val t0 = 1_000_000L
    check("screensaver after 2min idle",
        ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 120_000L, t0))
    check("screensaver not before 2min",
        !ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 119_999L, t0))
    check("screensaver dark ok",
        ScreensaverPolicy.shouldShow(
            AvatarState.DARK, t0 + 300_000L, t0))
    check("screensaver never recording",
        !ScreensaverPolicy.shouldShow(
            AvatarState.RECORDING, t0 + 300_000L, t0))
    check("screensaver never speaking/waiting/waking",
        !ScreensaverPolicy.shouldShow(
            AvatarState.SPEAKING, t0 + 300_000L, t0) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.WAITING, t0 + 300_000L, t0) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.WAKING, t0 + 300_000L, t0))

    // Waking override.
    check("waking overrides idle",
        WakingPolicy.effectiveState(AvatarState.IDLE, 100L, 3000L) ==
            AvatarState.WAKING)
    check("waking overrides dark/working",
        WakingPolicy.effectiveState(AvatarState.DARK, 100L, 3000L) ==
            AvatarState.WAKING &&
        WakingPolicy.effectiveState(AvatarState.WORKING, 100L, 3000L) ==
            AvatarState.WAKING)
    check("waking never overrides recording/speaking/waiting",
        WakingPolicy.effectiveState(AvatarState.RECORDING, 100L, 3000L) ==
            AvatarState.RECORDING &&
        WakingPolicy.effectiveState(AvatarState.SPEAKING, 100L, 3000L) ==
            AvatarState.SPEAKING &&
        WakingPolicy.effectiveState(AvatarState.WAITING, 100L, 3000L) ==
            AvatarState.WAITING)
    check("waking expires",
        WakingPolicy.effectiveState(AvatarState.IDLE, 3000L, 3000L) ==
            AvatarState.IDLE)

    println("ui: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

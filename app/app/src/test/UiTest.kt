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

    // Reply font size setting (0.18.2: font selectable,
    // default small; frame adapts since 0.18.3).
    check("font size from pref",
        ReplyFontSize.fromPref("small") == ReplyFontSize.SMALL &&
        ReplyFontSize.fromPref("medium") == ReplyFontSize.MEDIUM &&
        ReplyFontSize.fromPref("large") == ReplyFontSize.LARGE)
    check("font size default small",
        ReplyFontSize.fromPref(null) == ReplyFontSize.SMALL &&
        ReplyFontSize.fromPref("bogus") == ReplyFontSize.SMALL &&
        ReplyFontSize.SMALL.textSp == 15f)
    check("font size cycle",
        ReplyFontSize.SMALL.next() == ReplyFontSize.MEDIUM &&
        ReplyFontSize.MEDIUM.next() == ReplyFontSize.LARGE &&
        ReplyFontSize.LARGE.next() == ReplyFontSize.SMALL)
    check("font size grows",
        ReplyFontSize.SMALL.textSp < ReplyFontSize.MEDIUM.textSp &&
        ReplyFontSize.MEDIUM.textSp < ReplyFontSize.LARGE.textSp)

    // Pager flick (0.18.0): horizontal-dominant only, no wrap.
    check("pager left flick to settings",
        PagerPolicy.target(UiPage.MAIN, -100f, 10f, 48f) == UiPage.SETTINGS)
    check("pager right flick to menu",
        PagerPolicy.target(UiPage.MAIN, 100f, -10f, 48f) == UiPage.MENU)
    check("pager back to main",
        PagerPolicy.target(UiPage.MENU, -100f, 0f, 48f) == UiPage.MAIN &&
        PagerPolicy.target(UiPage.SETTINGS, 100f, 0f, 48f) == UiPage.MAIN)
    check("pager ends do not wrap",
        PagerPolicy.target(UiPage.MENU, 100f, 0f, 48f) == null &&
        PagerPolicy.target(UiPage.SETTINGS, -100f, 0f, 48f) == null)
    check("pager tap ignored",
        PagerPolicy.target(UiPage.MAIN, 10f, 2f, 48f) == null)
    check("pager vertical scroll ignored",
        PagerPolicy.target(UiPage.SETTINGS, -60f, 80f, 48f) == null &&
        PagerPolicy.target(UiPage.MAIN, -90f, 60f, 48f) == null)
    check("pager exactly 2x counts",
        PagerPolicy.target(UiPage.MAIN, -100f, 50f, 48f) == UiPage.SETTINGS)
    check("pager badge off-main only",
        PagerPolicy.badgeOnReply(UiPage.MENU) &&
        PagerPolicy.badgeOnReply(UiPage.SETTINGS) &&
        !PagerPolicy.badgeOnReply(UiPage.MAIN))
    check("reply font sizes",
        ReplyFontSize.SMALL.textSp == 15f &&
        ReplyFontSize.MEDIUM.textSp == 18f &&
        ReplyFontSize.LARGE.textSp == 20f)
    // 0.18.3: avatar back to original square; reply frame
    // takes the remaining height.
    check("avatar square height",
        MainLayout.avatarHeightPx(240) == 240 &&
        MainLayout.avatarHeightPx(0) == 0 &&
        MainLayout.avatarHeightPx(-5) == 0)
    // 0.18.4: no gap between avatar and reply bubble.
    check("avatar-reply gap is zero",
        MainLayout.AVATAR_REPLY_GAP_DP == 0)
    check("reply margins minimal, text clears buttons",
        MainLayout.REPLY_SIDE_MARGIN_DP <= 4 &&
        MainLayout.REPLY_BOTTOM_PADDING_DP >= 72 + 8 &&
        MainLayout.PAGE_MARKER_HEIGHT_DP in 2..4)
    check("reply frame adapts to remainder",
        MainLayout.replyHeightPx(432, 240, 120) == 72 &&
        MainLayout.replyHeightPx(432, 240, 432) == 0 &&
        MainLayout.replyHeightPx(300, 240, 120) == 0)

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

    // Chevron geometry (0.13.3): ink centered on view center.
    run {
        // 48x56dp at density 2 = 96x112px.
        val p = ChevronGeometry.points(96f, 112f, 2f)
        check("chevron tip at vertical center", p[3] == 56f)
        check("chevron symmetric around center",
            p[1] + p[5] == 112f && p[0] == p[4])
        check("chevron tip left of ends", p[2] < p[0])
        check("chevron ink height 18dp",
            p[5] - p[1] == 2f * ChevronGeometry.HALF_HEIGHT_DP * 2f)
        check("chevron ink width 10dp",
            p[0] - p[2] == 2f * ChevronGeometry.HALF_WIDTH_DP * 2f)
        // Any size: center stays the ink center.
        val q = ChevronGeometry.points(50f, 50f, 1f)
        check("chevron centered at any size",
            q[3] == 25f && q[1] + q[5] == 50f)
    }

    // Side-chat id (0.13.4): empty=main, UUID, paste extraction.
    run {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        check("sidechat empty is main", SideChatId.normalize("") == "")
        check("sidechat blank is main", SideChatId.normalize("  ") == "")
        check("sidechat null is main", SideChatId.normalize(null) == "")
        check("sidechat bare uuid", SideChatId.normalize(id) == id)
        check("sidechat uppercase lowered",
            SideChatId.normalize(id.uppercase()) == id)
        check("sidechat extracted from pasted line",
            SideChatId.normalize("Atom: `$id`") == id)
        check("sidechat garbage invalid",
            SideChatId.normalize("hello") == null)
        check("sidechat short invalid",
            SideChatId.normalize("123e4567-e89b") == null)
        check("sidechat long blob invalid",
            SideChatId.normalize("x".repeat(200) + id) == null)
        check("sidechat label main", SideChatId.label("") == "Main")
        check("sidechat label short",
            SideChatId.label(id) == "123e4567…")
        check("sidechat stored valid",
            SideChatId.isValidStored(id) &&
                SideChatId.isValidStored("") &&
                !SideChatId.isValidStored("nope"))
    }

    // Pairing PTT prompt (0.13.8).
    run {
        check("pairing prompt text",
            PairingPrompt.TEXT == "PTTボタンを押してください")
        check("pairing prompt shown while armed",
            PairingPrompt.shouldShow(true))
        check("pairing prompt hidden otherwise",
            !PairingPrompt.shouldShow(false))
    }

    // Side-chat list JSON import (0.14.4).
    run {
        val a = "123e4567-e89b-12d3-a456-426614174000"
        val b = "123e4567-e89b-12d3-a456-426614174001"
        val bare = SideChatList.parseReply(
            "[{\"name\":\"Atom\",\"id\":\"$a\"},{\"name\":\"Tips\",\"id\":\"$b\"}]"
        )
        check("list bare json", bare.size == 2 && bare[0].name == "Atom")
        val fenced = SideChatList.parseReply(
            "こちらです:\n```json\n[{\"name\":\"Atom\",\"id\":\"$a\"}]\n```\n以上"
        )
        check("list fenced with prose",
            fenced.size == 1 && fenced[0].id == a)
        val brackets = SideChatList.parseReply(
            "[注] [{\"name\":\"x]y\",\"id\":\"$a\"}]"
        )
        check("list bracket in name",
            brackets.size == 1 && brackets[0].name == "x]y")
        val messy = SideChatList.parseReply(
            "[{\"name\":\"bad\",\"id\":\"nope\"},{\"id\":\"$a\"}" +
                ",{\"name\":\"dup\",\"id\":\"$a\"}]"
        )
        check("list invalid skipped, dup dropped, name fallback",
            messy.size == 1 && messy[0].name == "123e4567…")
        check("list no json empty",
            SideChatList.parseReply("一覧はありません").isEmpty())
        check("list empty array empty",
            SideChatList.parseReply("[]").isEmpty())
        val round = SideChatList.decodeStored(SideChatList.encode(bare))
        check("list encode roundtrip", round == bare)
        check("list label name",
            SideChatList.labelFor(bare, b) == "Tips")
        check("list label main",
            SideChatList.labelFor(bare, "") == "Main")
        check("list prompt shape",
            SideChatList.PROMPT.contains("[{\"name\""))
    }

    // Reply bubble empty state (0.16.2, emptied 0.18.1)
    run {
        check("bubble empty when cleared",
            ReplyBubble.displayText("") == "")
        check("bubble reply passthrough",
            ReplyBubble.displayText("こんにちは") == "こんにちは")
        check("bubble placeholder empty",
            ReplyBubble.PLACEHOLDER.isEmpty())
    }

    println("ui: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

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

    // Pager flick (0.18.0; pages chats|main|menu since
    // 0.20.20): horizontal-dominant only, no wrap.
    check("pager left flick to menu",
        PagerPolicy.target(UiPage.MAIN, -100f, 10f, 48f) == UiPage.MENU)
    check("pager right flick to chats",
        PagerPolicy.target(UiPage.MAIN, 100f, -10f, 48f) == UiPage.CHATS)
    check("pager back to main",
        PagerPolicy.target(UiPage.CHATS, -100f, 0f, 48f) == UiPage.MAIN &&
        PagerPolicy.target(UiPage.MENU, 100f, 0f, 48f) == UiPage.MAIN)
    check("pager ends do not wrap",
        PagerPolicy.target(UiPage.CHATS, 100f, 0f, 48f) == null &&
        PagerPolicy.target(UiPage.MENU, -100f, 0f, 48f) == null)
    check("pager tap ignored",
        PagerPolicy.target(UiPage.MAIN, 10f, 2f, 48f) == null)
    check("pager vertical scroll ignored",
        PagerPolicy.target(UiPage.MENU, -60f, 80f, 48f) == null &&
        PagerPolicy.target(UiPage.MAIN, -90f, 60f, 48f) == null)
    check("pager exactly 2x counts",
        PagerPolicy.target(UiPage.MAIN, -100f, 50f, 48f) == UiPage.MENU)
    check("pager badge off-main only",
        PagerPolicy.badgeOnReply(UiPage.CHATS) &&
        PagerPolicy.badgeOnReply(UiPage.MENU) &&
        !PagerPolicy.badgeOnReply(UiPage.MAIN))
    // Menu page rows (0.20.20): settings / Note grey /
    // voice mode grey / geofence / alarm, summaries in.
    run {
        val rows = MenuPageRows.build("2件", "なし")
        check("menu rows order",
            rows.map { it.kind } == listOf(
                MenuPageRow.Kind.SETTINGS, MenuPageRow.Kind.NOTE,
                MenuPageRow.Kind.VOICE_MODE,
                MenuPageRow.Kind.GEOFENCE, MenuPageRow.Kind.MAP,
                MenuPageRow.Kind.ALARM
            ))
        check("menu placeholders greyed",
            !rows[1].enabled && !rows[2].enabled &&
            rows[0].enabled && rows[3].enabled &&
            rows[4].enabled && rows[5].enabled)
        check("menu summaries passed through",
            rows[3].subtitle == "2件" && rows[5].subtitle == "なし")
    }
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

    check("screensaver never while alarm ringing",
        !ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 300_000L, t0,
            alarmRinging = true) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.DARK, t0 + 300_000L, t0,
            alarmRinging = true))
    check("screensaver after ringing ends",
        ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 300_000L, t0,
            alarmRinging = false))

    // Screensaver delay setting (record 122).
    check("screensaver delay normalize/labels",
        ScreensaverDelay.normalize(30) == 30 &&
        ScreensaverDelay.normalize(45) == 120 &&
        ScreensaverDelay.normalize(0) == 0 &&
        ScreensaverDelay.labelJa(30) == "30秒" &&
        ScreensaverDelay.labelJa(60) == "1分" &&
        ScreensaverDelay.labelJa(120) == "2分" &&
        ScreensaverDelay.labelJa(600) == "10分" &&
        ScreensaverDelay.labelJa(0) == "なし")
    check("screensaver custom delay",
        ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 30_000L, t0, delaySec = 30) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 29_999L, t0, delaySec = 30) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 300_000L, t0, delaySec = 600))
    check("screensaver never when delay 0",
        !ScreensaverPolicy.shouldShow(
            AvatarState.IDLE, t0 + 3_600_000L, t0, delaySec = 0) &&
        !ScreensaverPolicy.shouldShow(
            AvatarState.WORKING, t0 + 3_600_000L, t0, delaySec = 0))
    check("screensaver delay rows one selected",
        SettingChoiceRows.screensaverDelay(300).let { rows ->
            rows.size == 6 &&
            rows.count { it.selected } == 1 &&
            rows.first { it.selected }.value == "300" &&
            rows.first { it.selected }.title == "5分"
        })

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
        check("list prompt asks display.chats (0.20.34)",
            SideChatList.prompt(true).contains("display.chats") &&
            !SideChatList.prompt(true).contains("JSON"))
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

    // Full-screen list overlays (0.18.9): large rows,
    // current-chat check, refresh/manual actions last.
    run {
        check("list rows tall and readable",
            FullScreenList.ROW_MIN_HEIGHT_DP >= 56 &&
            FullScreenList.TITLE_SP >= 16f &&
            FullScreenList.SUBTITLE_SP >= 12f &&
            FullScreenList.TITLE_SP > FullScreenList.SUBTITLE_SP)
        val a = "123e4567-e89b-12d3-a456-426614174000"
        val b = "123e4567-e89b-12d3-a456-426614174001"
        val entries = listOf(
            SideChatEntry("Atom", a), SideChatEntry("Tips", b)
        )
        val mainRows = ChatPickerRows.build(entries, "")
        check("picker main first and selected",
            mainRows.first().kind == ChatPickerRow.Kind.MAIN &&
            mainRows.first().selected &&
            mainRows.count { it.selected } == 1)
        check("picker order chats then actions",
            mainRows.map { it.kind } == listOf(
                ChatPickerRow.Kind.MAIN, ChatPickerRow.Kind.CHAT,
                ChatPickerRow.Kind.CHAT, ChatPickerRow.Kind.REFRESH,
                ChatPickerRow.Kind.MANUAL
            ))
        val sideRows = ChatPickerRows.build(entries, b)
        // Stage 2 order (0.20.21): selected first.
        check("picker current side chat checked",
            sideRows.single { it.selected }.title == "Tips" &&
            sideRows.single { it.selected }.subtitle == "現在地" &&
            sideRows.first().selected)
        check("picker unselected subtitle short id",
            sideRows.single { it.title == "Atom" }
                .subtitle == "123e4567…")
        val manualId = "123e4567-e89b-12d3-a456-426614174099"
        val manualRows = ChatPickerRows.build(entries, manualId)
        check("picker manual id outside list selects none",
            manualRows.none { it.selected } &&
            manualRows.last().subtitle.contains("123e4567…"))
        val emptyRows = ChatPickerRows.build(emptyList(), "")
        check("picker empty list still has actions",
            emptyRows.size == 3 && emptyRows.first().selected &&
            emptyRows.last().kind == ChatPickerRow.Kind.MANUAL)
        // Marker chat is machinery (0.20.20; id learned
        // via display.chats since 0.20.35): never a
        // picker row, even when current.
        val markerId = "123e4567-e89b-12d3-a456-4266141740ff"
        val withList = ChatPickerRows.build(
            entries + SideChatEntry(
                "Atomサイドチャット一覧", markerId
            ), markerId, emptySet(), markerId
        )
        check("picker excludes marker chat",
            withList.none { it.chatId == markerId } &&
            withList.none { it.selected })
        check("marker id normalize",
            SideChatList.normalizeMarkerId(markerId) ==
                markerId &&
            SideChatList.normalizeMarkerId(null) == null &&
            SideChatList.normalizeMarkerId("") == null &&
            SideChatList.normalizeMarkerId("nope") == null &&
            SideChatList.normalizeMarkerId("x $markerId") ==
                null)
        check("list prompt setup vs configured",
            SideChatList.prompt(false).contains("初期設定") &&
            SideChatList.prompt(false)
                .contains("marker_chat_id") &&
            SideChatList.prompt(true)
                .contains("marker_chat_id") &&
            !SideChatList.prompt(true).contains("初期設定"))
    }

    // Settings selection lists (0.18.10): one checked row
    // per list, choices visible instead of tap-cycling.
    run {
        val font = SettingChoiceRows.fontSize(ReplyFontSize.MEDIUM)
        check("choice font rows",
            font.map { it.value } == listOf("small", "medium", "large") &&
            font.single { it.selected }.title == "中" &&
            font[0].subtitle.contains("15sp"))
        val on = SettingChoiceRows.onOff(true, "on-sub", "off-sub")
        val off = SettingChoiceRows.onOff(false, "on-sub", "off-sub")
        check("choice onoff checked",
            on.single { it.selected }.value == "on" &&
            off.single { it.selected }.value == "off" &&
            on[0].subtitle == "on-sub" && on[1].subtitle == "off-sub")
        val engine = SettingChoiceRows.engine("sanotts")
        check("choice engine rows",
            engine.map { it.value } == listOf("system", "sanotts") &&
            engine.single { it.selected }.title == "sanoTTS")
        check("choice engine bogus is system",
            SettingChoiceRows.engine("bogus")
                .single { it.selected }.value == "system")
        val voices = listOf(
            "ja-jp-x-jad-lstm-embedded", "ja-JP-language"
        )
        val voiceRows = SettingChoiceRows.voice(
            "ja-jp-x-jad-lstm-embedded", voices
        )
        check("choice voice default first",
            voiceRows.first().value == "" &&
            voiceRows.first().title == "既定" &&
            !voiceRows.first().selected)
        check("choice voice current checked",
            voiceRows.single { it.selected }.value ==
                "ja-jp-x-jad-lstm-embedded" &&
            voiceRows.single { it.selected }.subtitle ==
                "ja-jp-x-jad-lstm-embedded")
        check("choice voice sorted stable",
            voiceRows.map { it.value } == listOf(
                "", "ja-JP-language", "ja-jp-x-jad-lstm-embedded"
            ))
        val missing = SettingChoiceRows.voice("gone", voices)
        check("choice voice missing falls to default",
            missing.single { it.selected }.value == "" &&
            missing.first().subtitle.contains("一覧にありません"))
        // Zero Japanese voices known (record 83 low):
        // the default row alone, selected, so 「既定」
        // stays choosable.
        val noVoices = SettingChoiceRows.voice(null, emptyList())
        check("choice voice zero voices default only",
            noVoices.size == 1 && noVoices[0].value == "" &&
                noVoices[0].title == "既定" &&
                noVoices[0].selected)
        val noVoicesStored =
            SettingChoiceRows.voice("gone", emptyList())
        check("choice voice zero voices stored falls back",
            noVoicesStored.size == 1 &&
                noVoicesStored[0].selected)
        val pitch = SettingChoiceRows.pitch(1.15f)
        check("choice pitch rows",
            pitch.size == SystemTtsPrefs.PITCH_STEPS.size &&
            pitch.single { it.selected }.title == "1.15×" &&
            pitch.single { it.selected }.value.toFloat() == 1.15f)
        check("choice pitch snaps stored",
            SettingChoiceRows.pitch(1.2f)
                .single { it.selected }.title == "1.15×")
        val rate = SettingChoiceRows.rate(0.9f)
        check("choice rate rows",
            rate.size == SystemTtsPrefs.RATE_STEPS.size &&
            rate.single { it.selected }.title == "0.90×" &&
            rate.single { it.title == "1.00×" }.subtitle == "標準")
        // Connection section alignment (0.18.11): service
        // start/stop and Wi-Fi start are selection rows
        // like the rest; token/service summaries are short
        // Japanese, token length only.
        val svcOn = SettingChoiceRows.service(true)
        val svcOff = SettingChoiceRows.service(false)
        check("choice service rows",
            svcOn.map { it.value } == listOf("start", "stop") &&
            svcOn.single { it.selected }.title == "開始" &&
            svcOff.single { it.selected }.title == "停止")
        val wifiUp =
            SettingChoiceRows.wifiSession(WifiLinkState.Up)
        val wifiDown = SettingChoiceRows.wifiSession(
            WifiLinkState.Disconnected(
                WifiFailureReason.STOPPED
            )
        )
        check("choice wifi single action row",
            wifiUp.size == 1 && wifiDown.size == 1 &&
            wifiUp.single().value == "start" &&
            wifiDown.single().value == "start")
        check("choice wifi up checked reconnect",
            wifiUp.single().selected &&
            wifiUp.single().title == "再接続する" &&
            wifiUp.single().subtitle.contains("接続中"))
        check("choice wifi down unchecked connect",
            !wifiDown.single().selected &&
            wifiDown.single().title == "接続する")
        // Record 83 #6: the row subtitle is the structured
        // summary — reconnecting shows attempt/reason/next,
        // auth-disconnected shows why.
        val wifiRetry = SettingChoiceRows.wifiSession(
            WifiLinkState.Reconnecting(
                3, 20, WifiFailureReason.DNS, 20_000
            )
        )
        check("choice wifi reconnecting subtitle",
            !wifiRetry.single().selected &&
            wifiRetry.single().title == "接続する" &&
            wifiRetry.single().subtitle.contains("DNS失敗") &&
            wifiRetry.single().subtitle.contains("3/20"))
        val wifiAuth = SettingChoiceRows.wifiSession(
            WifiLinkState.Disconnected(WifiFailureReason.AUTH)
        )
        check("choice wifi auth subtitle",
            wifiAuth.single().subtitle.contains("認証失敗"))
        check("connection token summary",
            ConnectionSettings.tokenSummary(null) == "未設定" &&
            ConnectionSettings.tokenSummary(0) == "未設定" &&
            ConnectionSettings.tokenSummary(48) ==
                "設定済み（長さ 48）")
        check("connection service summary",
            ConnectionSettings.serviceSummary(true) == "開始中" &&
            ConnectionSettings.serviceSummary(false) == "停止中")
        check("connection token note length only",
            ConnectionSettings.tokenInputNote(48, true)
                .contains("長さ 48") &&
            ConnectionSettings.tokenInputNote(null, false)
                .contains("サービス停止中でも保存できます") &&
            !ConnectionSettings.tokenInputNote(48, true)
                .contains("停止中でも"))
        check("choice connection kinds return",
            !SettingChoiceKind.SERVICE.stayOpen &&
            !SettingChoiceKind.WIFI_SESSION.stayOpen &&
            SettingChoiceKind.SERVICE.titleJa == "サービス" &&
            SettingChoiceKind.WIFI_SESSION.titleJa ==
                "Wi-Fiセッション")
        check("choice audition kinds stay open",
            SettingChoiceKind.TTS_VOICE.stayOpen &&
            SettingChoiceKind.TTS_PITCH.stayOpen &&
            SettingChoiceKind.TTS_RATE.stayOpen &&
            !SettingChoiceKind.REPLY_FONT_SIZE.stayOpen &&
            !SettingChoiceKind.TTS_ENGINE.stayOpen)
        // Former tap-toggles (0.18.25, record 87): choice
        // list like TTS on/off, apply and return.
        check("choice former toggle kinds return",
            !SettingChoiceKind.UPSIDE_ENABLED.stayOpen &&
            !SettingChoiceKind.REON_MONITORING.stayOpen &&
            SettingChoiceKind.UPSIDE_ENABLED.titleJa ==
                "逆さ演出" &&
            SettingChoiceKind.REON_MONITORING.titleJa ==
                "温湿度の監視")
        // Main-screen redesign (0.19.0, record 88/89).
        check("bubble timeout normalize/label",
            BubbleTimeout.normalize(10) == 10 &&
            BubbleTimeout.normalize(7) == 10 &&
            BubbleTimeout.normalize(0) == 0 &&
            BubbleTimeout.labelJa(0) == "消さない" &&
            BubbleTimeout.labelJa(20) == "20秒")
        check("bubble timeout hide policy",
            BubbleTimeout.shouldHide(10, true, true, 20_000, 10_000) &&
            !BubbleTimeout.shouldHide(10, true, true, 19_999, 10_000) &&
            !BubbleTimeout.shouldHide(10, false, true, 99_000, 0) &&
            !BubbleTimeout.shouldHide(0, true, true, 99_000, 0) &&
            !BubbleTimeout.shouldHide(10, true, false, 99_000, 0))
        // Record 114: the auto-hide clock refreshes while
        // non-idle, so a long read-aloud does not expire
        // the bubbles before speech even ends.
        check("bubble refresh while speaking",
            BubbleTimeout.refreshWhileActive(
                AvatarState.SPEAKING, true))
        check("bubble refresh while waiting/recording",
            BubbleTimeout.refreshWhileActive(
                AvatarState.WAITING, true) &&
            BubbleTimeout.refreshWhileActive(
                AvatarState.RECORDING, true))
        check("bubble no refresh while idle",
            !BubbleTimeout.refreshWhileActive(
                AvatarState.IDLE, true))
        check("bubble no refresh without bubbles",
            !BubbleTimeout.refreshWhileActive(
                AvatarState.SPEAKING, false))
        check("bubble timeout rows",
            SettingChoiceRows.bubbleTimeout(10)
                .count { it.selected } == 1 &&
            SettingChoiceRows.bubbleTimeout(10)
                .first { it.selected }.value == "10" &&
            !SettingChoiceKind.BUBBLE_TIMEOUT.stayOpen)
        // Manual TTS maintenance (0.20.18, record 121):
        // action rows, none checked, list stays open so
        // the result and refreshed status are visible.
        check("tts maintenance kind stays open",
            SettingChoiceKind.TTS_MAINTENANCE.stayOpen &&
            SettingChoiceKind.TTS_MAINTENANCE.titleJa ==
                "TTS再接続・音声リスト")
        check("tts maintenance rows",
            SettingChoiceRows.ttsMaintenance(
                "jp.poi.chibitts・声3件"
            ).let { rows ->
                rows.size == 2 &&
                    rows.none { it.selected } &&
                    rows[0].value == "reconnect" &&
                    rows[0].subtitle.contains("声3件") &&
                    rows[1].value == "refresh_voices"
            })
        check("main screen centered mode",
            MainScreenMode.centered(AvatarState.IDLE, false, false) &&
            MainScreenMode.centered(AvatarState.DARK, false, false) &&
            !MainScreenMode.centered(AvatarState.IDLE, true, false) &&
            // Recording stays centered (0.19.1); bubbles
            // showing mid-recording still move it up.
            MainScreenMode.centered(AvatarState.RECORDING, false, false) &&
            !MainScreenMode.centered(AvatarState.RECORDING, true, false) &&
            !MainScreenMode.centered(AvatarState.SPEAKING, false, false) &&
            !MainScreenMode.centered(AvatarState.IDLE, false, true) &&
            MainScreenMode.cameraLarge(true) &&
            !MainScreenMode.cameraLarge(false))
    }


    // UI reorg stage 2/3 (0.20.21, record 125): list
    // order selected > badged > JSON order, badge
    // transitions, idle chat-name header, dummy alert.
    run {
        val a = "123e4567-e89b-12d3-a456-426614174000"
        val b = "123e4567-e89b-12d3-a456-426614174001"
        val c = "123e4567-e89b-12d3-a456-426614174002"
        val entries = listOf(
            SideChatEntry("A", a), SideChatEntry("B", b),
            SideChatEntry("C", c)
        )
        val ordered = ChatPickerRows.build(
            entries, c, setOf(a, ""))
        check("order selected > badged > json",
            ordered.take(5).map { it.title } ==
                listOf("C", "メイン", "A", "B", "一覧を更新"))
        check("order badge dots point only",
            ordered.single { it.title == "A" }.badge &&
            ordered.single { it.title == "メイン" }.badge &&
            !ordered.single { it.title == "B" }.badge &&
            !ordered.single { it.title == "C" }.badge &&
            ordered.single { it.title == "A" }
                .subtitle == "新着あり")
        val plain = ChatPickerRows.build(entries, "")
        check("order no badges keeps json order",
            plain.take(4).map { it.title } ==
                listOf("メイン", "A", "B", "C"))
        val stale = ChatPickerRows.build(entries, a, setOf(a))
        check("order selected never badged",
            stale.first().title == "A" && !stale.first().badge)

        check("badge parse main and clear",
            ChatBadges.parseRequest(
                mapOf("chat_id" to "")) ==
                ChatBadges.Request("", false) &&
            ChatBadges.parseRequest(
                mapOf("chat_id" to a, "clear" to true)) ==
                ChatBadges.Request(a, true))
        check("badge parse rejects junk",
            ChatBadges.parseRequest(emptyMap()) == null &&
            ChatBadges.parseRequest(
                mapOf("chat_id" to "nope")) == null &&
            ChatBadges.parseRequest(
                mapOf("chat_id" to "x $a")) == null &&
            ChatBadges.parseRequest(
                mapOf("chat_id" to a, "clear" to "yes")) == null)
        var badges = ChatBadges.apply(
            emptySet(), ChatBadges.Request(a, false), c)
        badges = ChatBadges.apply(
            badges, ChatBadges.Request("", false), c)
        check("badge apply set", badges == setOf(a, ""))
        check("badge apply skips open chat",
            ChatBadges.apply(
                badges, ChatBadges.Request(c, false), c) ==
                badges &&
            ChatBadges.apply(
                badges, ChatBadges.Request(a, false), a) ==
                setOf(""))
        check("badge clear and open-clear",
            ChatBadges.apply(
                badges, ChatBadges.Request(a, true), c) ==
                setOf("") &&
            ChatBadges.clearedOnOpen(badges, "") == setOf(a) &&
            ChatBadges.clearedOnOpen(badges, c) == badges)
        check("badge encode decode round-trip",
            ChatBadges.decodeStored(
                ChatBadges.encode(badges)) == badges &&
            ChatBadges.decodeStored(null).isEmpty() &&
            ChatBadges.decodeStored("garbage").isEmpty() &&
            ChatBadges.decodeStored(
                "[\"\",\"bad\",\"$b\"]") == setOf("", b))
        check("badge colour is blue (0.20.22)",
            ChatBadges.COLOR_ARGB == 0xFF1D9BF0.toInt() &&
            (ChatBadges.COLOR_ARGB and 0xFF) >
                ((ChatBadges.COLOR_ARGB shr 16) and 0xFF))
        // display.chats (0.20.34, record 137): pushed
        // list + additive badge flags.
        val pushed = ChatListCommand.parseRequest(mapOf(
            "chats" to listOf(
                mapOf("name" to "A", "id" to a, "badge" to true),
                mapOf("name" to "B", "id" to b),
                mapOf("name" to "dup", "id" to a),
                mapOf("name" to "list", "id" to
                    "123e4567-e89b-12d3-a456-4266141740ff",
                    "badge" to true)
            ),
            "main_badge" to true,
            "marker_chat_id" to
                "123e4567-e89b-12d3-a456-4266141740ff"
        ))
        check("chats parse entries badges main",
            pushed != null &&
            pushed.entries.map { it.id } == listOf(a, b) &&
            pushed.badgeIds == setOf(a) && pushed.mainBadge &&
            pushed.markerChatId ==
                "123e4567-e89b-12d3-a456-4266141740ff")
        check("chats parse rejects junk",
            ChatListCommand.parseRequest(emptyMap()) == null &&
            ChatListCommand.parseRequest(
                mapOf("chats" to emptyList<Any>())) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(
                    mapOf("name" to "x", "id" to "nope")))) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(
                    mapOf("name" to "x", "id" to "x $a")))) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(mapOf(
                    "name" to "x", "id" to a,
                    "badge" to "yes")))) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(mapOf("name" to "x", "id" to a)),
                "main_badge" to "yes")) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(mapOf("name" to "x", "id" to a)),
                "marker_chat_id" to "nope")) == null &&
            ChatListCommand.parseRequest(mapOf(
                "chats" to listOf(mapOf("name" to "x", "id" to a)),
                "marker_chat_id" to "")) == null)
        check("chats parse drops stored marker",
            ChatListCommand.parseRequest(
                mapOf("chats" to listOf(
                    mapOf("name" to "A", "id" to a),
                    mapOf("name" to "M", "id" to c))),
                storedMarkerId = c
            )?.entries?.map { it.id } == listOf(a))
        val appliedList = ChatBadges.applyList(
            setOf(b, c), pushed!!, c)
        check("chats apply adds prunes skips open",
            appliedList == setOf(a, b, ""))
        check("chats apply never clears by absence",
            ChatBadges.applyList(
                appliedList,
                ChatListCommand.Request(entries, emptySet(), false),
                c) == setOf(a, b, ""))
        check("chats spec shape",
            ChatListCommand.COMMAND == "display.chats" &&
            (ChatListCommand.spec()["required"] as Map<*, *>)
                .containsKey("chats") &&
            (ChatListCommand.spec()["optional"] as Map<*, *>)
                .containsKey("marker_chat_id"))
        check("badge spec shape",
            ChatBadges.spec()["description"] is String &&
            (ChatBadges.spec()["required"] as Map<*, *>)
                .containsKey("chat_id"))

        check("chat name header idle only, default off path",
            ChatNameHeader.shouldShow(
                true, AvatarState.IDLE, false, false) &&
            !ChatNameHeader.shouldShow(
                false, AvatarState.IDLE, false, false) &&
            !ChatNameHeader.shouldShow(
                true, AvatarState.RECORDING, false, false) &&
            !ChatNameHeader.shouldShow(
                true, AvatarState.IDLE, true, false) &&
            !ChatNameHeader.shouldShow(
                true, AvatarState.IDLE, false, true))
        val headerRows = SettingChoiceRows.chatNameHeader(false)
        check("chat name header choice rows",
            headerRows.size == 2 &&
            headerRows.single { it.selected }.value == "off")
        val alertRows = SettingChoiceRows.badgeAlert(null)
        check("badge alert rows (real since 0.20.23)",
            alertRows.size == 3 &&
            alertRows.single { it.selected }.value ==
                BadgeAlertMode.LED &&
            !alertRows[1].subtitle.contains("準備中") &&
            !alertRows[2].subtitle.contains("準備中") &&
            BadgeAlertMode.normalize("junk") ==
                BadgeAlertMode.LED)

        // Audio policy (0.20.23, record 126).
        check("manner silences speech/beep/badge",
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.FOLLOW) ==
                AudioPolicy.Decision.VIBRATE &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.BEEP,
                AudioPolicy.RINGER_SILENT,
                null) == AudioPolicy.Decision.VIBRATE &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.BADGE,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.FOLLOW) ==
                AudioPolicy.Decision.VIBRATE)
        check("alarm always sounds, normal sounds",
            AudioPolicy.decide(
                AudioPolicy.SoundKind.ALARM,
                AudioPolicy.RINGER_SILENT,
                AudioPolicy.FOLLOW) ==
                AudioPolicy.Decision.SOUND &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_NORMAL,
                AudioPolicy.FOLLOW) ==
                AudioPolicy.Decision.SOUND)
        check("always-sound setting overrides manner",
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_SILENT,
                AudioPolicy.ALWAYS) ==
                AudioPolicy.Decision.SOUND &&
            AudioPolicy.normalizeBehavior("junk") ==
                AudioPolicy.EARPHONE &&
            AudioPolicy.normalizeBehavior(null) ==
                AudioPolicy.EARPHONE &&
            AudioPolicy.normalizeBehavior(
                AudioPolicy.FOLLOW) ==
                AudioPolicy.FOLLOW)
        check("manner sounds with earphone connected",
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.EARPHONE, true) ==
                AudioPolicy.Decision.SOUND &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.BEEP,
                AudioPolicy.RINGER_SILENT,
                null, true) ==
                AudioPolicy.Decision.SOUND &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.BADGE,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.EARPHONE, true) ==
                AudioPolicy.Decision.SOUND &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.EARPHONE, false) ==
                AudioPolicy.Decision.VIBRATE &&
            AudioPolicy.decide(
                AudioPolicy.SoundKind.SPEECH,
                AudioPolicy.RINGER_VIBRATE,
                AudioPolicy.FOLLOW, true) ==
                AudioPolicy.Decision.VIBRATE &&
            AudioPolicy.isEarphoneOutputType(
                AudioPolicy.TYPE_WIRED_HEADSET) &&
            AudioPolicy.isEarphoneOutputType(
                AudioPolicy.TYPE_WIRED_HEADPHONES) &&
            AudioPolicy.isEarphoneOutputType(
                AudioPolicy.TYPE_BLUETOOTH_A2DP) &&
            AudioPolicy.isEarphoneOutputType(
                AudioPolicy.TYPE_BLUETOOTH_SCO) &&
            !AudioPolicy.isEarphoneOutputType(2))
        check("badge sound is system sound, own routing",
            AudioPolicy.badgeSoundUsage(false) ==
                AudioPolicy.USAGE_MEDIA &&
            AudioPolicy.badgeSoundUsage(true) ==
                AudioPolicy.USAGE_VOICE_COMMUNICATION &&
            AudioPolicy.badgeSoundOutputType(
                wiredPlugged = false,
                btA2dpPresent = true,
                scoConnected = false) ==
                AudioPolicy.TYPE_BLUETOOTH_A2DP &&
            AudioPolicy.badgeSoundOutputType(
                wiredPlugged = false,
                btA2dpPresent = true,
                scoConnected = true) ==
                AudioPolicy.TYPE_BLUETOOTH_SCO &&
            AudioPolicy.badgeSoundOutputType(
                wiredPlugged = true,
                btA2dpPresent = true,
                scoConnected = false) == null &&
            AudioPolicy.badgeSoundOutputType(
                wiredPlugged = false,
                btA2dpPresent = false,
                scoConnected = false) == null)
        check("mic route priority wired > sco > builtin",
            AudioPolicy.micRoute(true, true, true, true) ==
                AudioPolicy.MicRoute.WIRED &&
            AudioPolicy.micRoute(false, true, true, true) ==
                AudioPolicy.MicRoute.BT_SCO &&
            AudioPolicy.micRoute(false, true, false, true) ==
                AudioPolicy.MicRoute.BUILTIN &&
            AudioPolicy.micRoute(false, true, true, false) ==
                AudioPolicy.MicRoute.BUILTIN &&
            AudioPolicy.micRoute(false, false, true, true) ==
                AudioPolicy.MicRoute.BUILTIN)
        check("output pin only for bt without wired",
            AudioPolicy.preferredOutputType(false, true) ==
                AudioPolicy.TYPE_BLUETOOTH_A2DP &&
            AudioPolicy.preferredOutputType(true, true) ==
                null &&
            AudioPolicy.preferredOutputType(false, false) ==
                null)
        check("beep rides sco downlink while sco up",
            AudioPolicy.beepOutputType(false, true, true) ==
                AudioPolicy.TYPE_BLUETOOTH_SCO &&
            AudioPolicy.beepOutputType(false, true, false) ==
                AudioPolicy.TYPE_BLUETOOTH_A2DP &&
            AudioPolicy.beepOutputType(true, true, true) ==
                null &&
            AudioPolicy.beepSampleRateHz(true) == 8_000 &&
            AudioPolicy.beepSampleRateHz(false) == 44_100)
        check("sco hangup ends toggle only when wanted+recording",
            AudioPolicy.scoHangupEndsToggle(true, true) &&
            !AudioPolicy.scoHangupEndsToggle(false, true) &&
            !AudioPolicy.scoHangupEndsToggle(true, false) &&
            !AudioPolicy.scoHangupEndsToggle(false, false))
        check("digital silence guard threshold",
            AudioPolicy.isDigitalSilence(0) &&
            AudioPolicy.isDigitalSilence(7) &&
            AudioPolicy.isDigitalSilence(10) &&
            !AudioPolicy.isDigitalSilence(11, 50) &&
            !AudioPolicy.isDigitalSilence(644, 20))
        check("near-silence guard catches starved sco noise",
            AudioPolicy.isDigitalSilence(83, 13) &&
            !AudioPolicy.isDigitalSilence(83, 40) &&
            !AudioPolicy.isDigitalSilence(500, 5))
        check("sco focus gain transient exclusive",
            AudioPolicy.SCO_FOCUS_GAIN == 4)
        check("sco keepalive 8k 100ms chunks",
            AudioPolicy.SCO_KEEPALIVE_RATE_HZ == 8_000 &&
            AudioPolicy.SCO_KEEPALIVE_CHUNK_SAMPLES ==
                AudioPolicy.SCO_KEEPALIVE_RATE_HZ / 10)
        check("capture buffer 1s sco, 200ms others",
            AudioPolicy.captureBufferBytes(
                AudioPolicy.MicRoute.BT_SCO,
                16_000, 1280) == 32_000 &&
            AudioPolicy.captureBufferBytes(
                AudioPolicy.MicRoute.BT_SCO,
                16_000, 40_000) == 40_000 &&
            AudioPolicy.captureBufferBytes(
                AudioPolicy.MicRoute.BUILTIN,
                16_000, 1280) == 6_400 &&
            AudioPolicy.captureBufferBytes(
                AudioPolicy.MicRoute.WIRED,
                16_000, 1280) == 6_400)
        check("capture rate 16k all routes (sco+mic)",
            AudioPolicy.captureRateHz(
                AudioPolicy.MicRoute.BT_SCO) == 16_000 &&
            AudioPolicy.captureRateHz(
                AudioPolicy.MicRoute.WIRED) == 16_000 &&
            AudioPolicy.captureRateHz(
                AudioPolicy.MicRoute.BUILTIN) == 16_000)
        val up = Upsampler2x()
        val upOut = ShortArray(8)
        val upN = up.process(
            shortArrayOf(0, 100, 200), 3, upOut)
        val upOut2 = ShortArray(4)
        val upN2 = up.process(
            shortArrayOf(300), 1, upOut2)
        check("upsampler2x linear with chunk state",
            upN == 6 && upOut[0].toInt() == 0 &&
            upOut[1].toInt() == 0 &&
            upOut[2].toInt() == 50 &&
            upOut[3].toInt() == 100 &&
            upOut[4].toInt() == 150 &&
            upOut[5].toInt() == 200 &&
            upN2 == 2 && upOut2[0].toInt() == 250 &&
            upOut2[1].toInt() == 300)
        val silentRows = SettingChoiceRows.silentMode(null)
        check("silent mode rows default earphone",
            silentRows.size == 3 &&
            silentRows.single { it.selected }.value ==
                AudioPolicy.EARPHONE)
        val btMicRows =
            SettingChoiceRows.btEarphoneMic(true)
        check("bt earphone mic rows default on",
            btMicRows.size == 2 &&
            btMicRows.single { it.selected }.value == "on")
    }

    println("ui: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

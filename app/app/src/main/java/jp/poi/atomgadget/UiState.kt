package jp.poi.atomgadget

/**
 * UI redesign (0.13.0): pure (Android-free) UI logic so it can be
 * unit-tested on the JVM like AvatarState.kt / HeadsetSpike.kt.
 *
 * - ChatHistory: last ~16 turns, persisted across restart.
 *   Turns store reply + timestamp, plus the own-turn user
 *   utterance in [ChatTurn.userText] when the message.user
 *   transcript was captured (0.13.2); reply-only otherwise.
 * - ReplyFontSize: bubble text size setting (frame height fixed).
 * - ReplyBubble: main-screen bubble empty-state text.
 * - UiBrightness / ScreensaverPolicy: window brightness and the
 *   idle screensaver decision.
 * See 038-UI-REDESIGN.md.
 */

data class ChatTurn(
    val timestampMs: Long,
    val reply: String,
    val userText: String? = null
)

object ChatHistory {
    const val MAX_TURNS = 16

    /** Append [turn], keeping only the newest [MAX_TURNS]. */
    fun append(turns: List<ChatTurn>, turn: ChatTurn): List<ChatTurn> =
        (turns + turn).takeLast(MAX_TURNS)

    /**
     * One turn per line: `timestampMs<TAB>userField<TAB>reply`.
     * userField is empty when there is no transcript, otherwise
     * "=" + escaped text (so an empty-string transcript would
     * still round-trip distinctly). Escaping covers backslash,
     * tab, CR and LF, so arbitrary reply text survives.
     */
    fun encode(turns: List<ChatTurn>): String =
        turns.takeLast(MAX_TURNS).joinToString("\n") { t ->
            val user = t.userText?.let { "=" + escape(it) } ?: ""
            "${t.timestampMs}\t$user\t${escape(t.reply)}"
        }

    /** Inverse of [encode]; malformed lines are skipped, and the
     *  result is capped at [MAX_TURNS] newest. */
    fun decode(text: String?): List<ChatTurn> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<ChatTurn>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val parts = line.split('\t')
            if (parts.size != 3) continue
            val ts = parts[0].toLongOrNull() ?: continue
            val user = when {
                parts[1].isEmpty() -> null
                parts[1].startsWith("=") -> unescape(parts[1].substring(1))
                else -> continue
            }
            out.add(ChatTurn(ts, unescape(parts[2]), user))
        }
        return out.takeLast(MAX_TURNS)
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '\t' -> sb.append("\\t")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    '\\' -> sb.append('\\')
                    't' -> sb.append('\t')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    else -> { sb.append(c); sb.append(s[i + 1]) }
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }
}

/**
 * Reply bubble font size setting (small / medium / large).
 *
 * 0.18.2: only the font size is selectable. Since 0.18.3
 * the frame height is whatever remains under the square
 * avatar (see [MainLayout]).
 * Default is SMALL (15sp, the size the owner was using);
 * a stored former reply_frame_size value still maps to
 * the same-named font size (see MainActivity).
 */
enum class ReplyFontSize(
    val prefValue: String,
    val labelJa: String,
    val textSp: Float
) {
    SMALL("small", "小", 15f),
    MEDIUM("medium", "中", 18f),
    LARGE("large", "大", 20f);

    fun next(): ReplyFontSize = when (this) {
        SMALL -> MEDIUM
        MEDIUM -> LARGE
        LARGE -> SMALL
    }

    companion object {
        fun fromPref(value: String?): ReplyFontSize =
            values().firstOrNull { it.prefValue == value } ?: SMALL
    }
}

/**
 * Main-screen vertical split (0.18.3): the avatar is back
 * to its original square (height == width, full-bleed),
 * and the reply frame takes the remaining flexible height
 * instead of a fixed share that squeezed the avatar.
 */
object MainLayout {
    /**
     * Gap between avatar and reply bubble (0.18.4): none.
     * The state label between them is GONE while idle, so
     * the bubble sits directly under the square avatar.
     */
    const val AVATAR_REPLY_GAP_DP = 0

    /** Reply bubble side margin (0.18.4): minimal. */
    const val REPLY_SIDE_MARGIN_DP = 4

    /**
     * Reply bubble bottom padding (0.18.4): the bubble
     * background extends to the screen bottom, behind the
     * overlaid bottom buttons; this padding keeps the
     * scrolling text viewport above them (camera 72dp +
     * button-row bottom padding 8dp + marker bar ~5dp +
     * breathing room).
     */
    const val REPLY_BOTTOM_PADDING_DP = 92

    /** Page marker bar segment height (0.18.4, was dots). */
    const val PAGE_MARKER_HEIGHT_DP = 3

    /** Square avatar height for a given frame width. */
    fun avatarHeightPx(widthPx: Int): Int = widthPx.coerceAtLeast(0)

    /** Reply frame height: all flexible space left over. */
    fun replyHeightPx(
        totalPx: Int, avatarPx: Int, fixedPx: Int
    ): Int = (totalPx - avatarPx - fixedPx).coerceAtLeast(0)
}

/**
 * Main-screen reply bubble empty state (0.16.2): the bubble
 * is cleared when voice input starts and after a side-chat
 * switch, so a stale reply never sits on screen while the
 * owner is talking or looking at another chat. Since 0.18.1
 * the cleared state is simply empty — the old "PTTを押して
 * 話しかけてください" prompt was dropped once history got
 * its own bottom-left button (the bubble is no longer the
 * history entry point).
 */
object ReplyBubble {
    const val PLACEHOLDER = ""

    /** Bubble text for [lastReplyText]; empty when cleared. */
    fun displayText(lastReplyText: String): String = lastReplyText
}

/**
 * Window brightness (0.13.0): bright while recording so the
 * meter/state read at a glance, dimmer at idle to save battery
 * and glare, near-dark under the screensaver. Values are
 * WindowManager.LayoutParams.screenBrightness (0..1); the
 * Activity restores the system default (-1) on pause.
 */
object UiBrightness {
    const val RECORDING = 1.0f
    const val ACTIVE = 0.7f
    const val IDLE = 0.4f
    const val SCREENSAVER = 0.08f

    fun forState(state: AvatarState, screensaverShowing: Boolean): Float =
        when {
            screensaverShowing -> SCREENSAVER
            state == AvatarState.RECORDING -> RECORDING
            state == AvatarState.IDLE || state == AvatarState.DARK -> IDLE
            else -> ACTIVE
        }
}

/**
 * Idle screensaver (0.13.0): after ~2 min without interaction on
 * the main screen, show clock + dim avatar. Only in quiet
 * states — recording / waiting / speaking / waking keep the
 * normal screen — and only while the Activity is resumed on
 * the main view (the caller checks those).
 */
object ScreensaverPolicy {
    const val IDLE_AFTER_MS = 120_000L

    fun shouldShow(
        state: AvatarState,
        nowMs: Long,
        lastInteractionMs: Long,
        alarmRinging: Boolean = false,
        delaySec: Int = ScreensaverDelay.DEFAULT_SEC
    ): Boolean {
        // Record 122: configurable delay; 0 = never start.
        val delay = ScreensaverDelay.normalize(delaySec)
        if (delay == 0) return false
        // Record 83 #15: the ring timeout (5 min) is
        // longer than the idle delay (2 min), so without
        // this exclusion the screensaver dimmed over the
        // ringing screen and swallowed the first tap on
        // stop/snooze.
        if (alarmRinging) return false
        val quiet = state == AvatarState.IDLE ||
            state == AvatarState.DARK ||
            state == AvatarState.WORKING
        return quiet && nowMs - lastInteractionMs >= delay * 1000L
    }
}

/**
 * Screensaver start delay (0.20.19, record 122): how long
 * without interaction before the clock screensaver starts.
 * 0 = never start (the screen then follows the normal
 * system timeout). Default keeps the old fixed 2 min.
 */
object ScreensaverDelay {
    const val DEFAULT_SEC = 120
    val CHOICES_SEC = listOf(30, 60, 120, 300, 600, 0)
    fun normalize(sec: Int): Int =
        if (sec in CHOICES_SEC) sec else DEFAULT_SEC
    fun labelJa(sec: Int): String = when (normalize(sec)) {
        0 -> "なし"
        30 -> "30秒"
        else -> "${normalize(sec) / 60}分"
    }
}

/**
 * Wake-from-sleep avatar (0.13.0): briefly show the waking face
 * after the screen comes back on, unless something more
 * important (recording / waiting / speaking) is happening.
 */
object WakingPolicy {
    const val WAKING_DURATION_MS = 3_000L

    fun effectiveState(
        runtimeState: AvatarState,
        nowMs: Long,
        wakingUntilMs: Long
    ): AvatarState =
        if (nowMs < wakingUntilMs &&
            (runtimeState == AvatarState.IDLE ||
                runtimeState == AvatarState.DARK ||
                runtimeState == AvatarState.WORKING)
        ) {
            AvatarState.WAKING
        } else {
            runtimeState
        }
}

/**
 * Pairing-confirm prompt (0.13.8): while a pairing prompt waits
 * for the physical PTT press, the main screen says so
 * prominently instead of only showing the fallback confirm
 * button (device feedback during re-pairing: the PTT wait was
 * not obvious). Shown exactly while confirmation is armed.
 */
object PairingPrompt {
    const val TEXT = "PTTボタンを押してください"

    fun shouldShow(confirmEnabled: Boolean): Boolean = confirmEnabled
}

/**
 * Header back chevron geometry (0.13.3). The "‹" text glyph's
 * ink sits low in its em box, so centering its line box against
 * the 18sp title left it visibly below the title ink even with
 * includeFontPadding=false (device photos, 0.13.1 fix failed).
 * Drawing the chevron geometrically centers its ink on the bar's
 * vertical center by construction, same center the title's
 * CENTER_VERTICAL gravity uses. Points are in view pixels:
 * [topX, topY, tipX, tipY, bottomX, bottomY].
 */
object ChevronGeometry {
    /** Half-height of the chevron ink, in dp. */
    const val HALF_HEIGHT_DP = 9f

    /** Half-width of the chevron ink, in dp. */
    const val HALF_WIDTH_DP = 5f

    /** Stroke width, in dp. */
    const val STROKE_DP = 2.5f

    fun points(widthPx: Float, heightPx: Float, density: Float): FloatArray {
        val cx = widthPx / 2f
        val cy = heightPx / 2f
        val hw = HALF_WIDTH_DP * density
        val hh = HALF_HEIGHT_DP * density
        return floatArrayOf(
            cx + hw, cy - hh,
            cx - hw, cy,
            cx + hw, cy + hh
        )
    }
}

/**
 * Side-chat session_id setting (0.13.4). The gadget protocol
 * has no chat-list endpoint; session_id is entered manually
 * (StopWatch does the same). Empty = main chat. Paste-friendly:
 * a UUID embedded in pasted text (e.g. copied from a chat
 * message naming the id) is extracted; anything else invalid.
 */
object SideChatId {
    private val UUID_RE = Regex(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
            "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    )

    /**
     * Normalized id: "" for empty/main, lowercase UUID when
     * valid (or extractable from pasted text), null invalid.
     */
    fun normalize(input: String?): String? {
        val text = input?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val match = UUID_RE.find(text) ?: return null
        // A bare id, or one embedded in a short pasted line;
        // reject long blobs so a stray paste cannot silently
        // retarget the gadget at some other chat.
        if (text.length > match.value.length + 64) return null
        return match.value.lowercase()
    }

    fun isValidStored(id: String?): Boolean =
        id.isNullOrEmpty() || UUID_RE.matches(id)

    /** Settings summary: Main, or short id prefix. */
    fun label(id: String?): String =
        if (id.isNullOrEmpty()) "Main" else id.take(8) + "…"
}

/** One side chat from the imported list (0.14.4). */
data class SideChatEntry(val name: String, val id: String)

/**
 * Side-chat list JSON import (0.14.4). The protocol has no
 * chat-list endpoint, so the gadget asks Muse itself: it
 * posts [PROMPT] as a text turn and extracts the JSON array
 * from the reply. Extraction is robust to code fences and
 * surrounding prose: every '[' is tried as an array start
 * (balanced scan respecting strings), the first candidate
 * that parses into valid entries wins. Entries need a UUID
 * id (SideChatId rules); name falls back to the short id.
 * Duplicates by id are dropped, order preserved, cap 64.
 */
object SideChatList {
    const val MAX_ENTRIES = 64

    const val PROMPT =
        "サイドチャットのID一覧をJSON形式 " +
            "[{\"name\":\"サイドチャット名\",\"id\":\"サイドチャットID\"},...] " +
            "で出力して。説明文なしでJSONだけ返して"

    /** Entries from a reply text; empty when none parse. */
    fun parseReply(text: String): List<SideChatEntry> {
        var from = 0
        while (true) {
            val start = text.indexOf('[', from)
            if (start < 0) return emptyList()
            val end = balancedEnd(text, start)
            if (end > start) {
                val entries = try {
                    entriesFrom(MiniJson.parse(text.substring(start, end + 1)))
                } catch (_: Exception) {
                    emptyList()
                }
                if (entries.isNotEmpty()) return entries
            }
            from = start + 1
        }
    }

    /** Index of the ']' balancing the '[' at [start], or -1. */
    private fun balancedEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '[', '{' -> depth++
                ']', '}' -> {
                    depth--
                    if (depth == 0) return if (c == ']') i else -1
                    if (depth < 0) return -1
                }
            }
        }
        return -1
    }

    private fun entriesFrom(value: Any?): List<SideChatEntry> {
        val list = value as? List<*> ?: return emptyList()
        val seen = HashSet<String>()
        val out = ArrayList<SideChatEntry>()
        for (item in list) {
            val map = item as? Map<*, *> ?: continue
            val rawId = (map["id"] as? String)
                ?: (map["session_id"] as? String) ?: continue
            val id = SideChatId.normalize(rawId) ?: continue
            if (id.isEmpty() || !seen.add(id)) continue
            val name = (map["name"] as? String)?.trim()
                ?.takeIf { it.isNotEmpty() } ?: SideChatId.label(id)
            out.add(SideChatEntry(name.take(80), id))
            if (out.size >= MAX_ENTRIES) break
        }
        return out
    }

    /** Persisted form: the same JSON array shape. */
    fun encode(entries: List<SideChatEntry>): String =
        MiniJson.stringify(entries.map {
            linkedMapOf<String, Any?>("name" to it.name, "id" to it.id)
        })

    fun decodeStored(text: String?): List<SideChatEntry> {
        if (text.isNullOrEmpty()) return emptyList()
        return try {
            entriesFrom(MiniJson.parse(text))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Display name for [id] from the list, or short-id label. */
    fun labelFor(entries: List<SideChatEntry>, id: String?): String =
        if (id.isNullOrEmpty()) "Main"
        else entries.firstOrNull { it.id == id }?.name
            ?: SideChatId.label(id)
}

/**
 * Full-screen list overlays (0.18.9): the side-chat picker
 * and NFC tag list used to be AlertDialog item lists, which
 * are cramped on the 240dp-wide Atom screen (small rows, a
 * short scrolling window, names truncated). Both are now
 * full-screen overlay screens like history/log, sharing
 * these row metrics: tall touch targets, a large title and
 * a muted subtitle line. Pure constants so the sizes are
 * pinned by test-ui.
 */
object FullScreenList {
    /** Minimum row height: comfortably tappable, 2 text lines. */
    const val ROW_MIN_HEIGHT_DP = 64
    const val TITLE_SP = 17f
    const val SUBTITLE_SP = 13f
    /** Selected-row check mark column width. */
    const val CHECK_WIDTH_DP = 36
}

/** One row of the full-screen side-chat picker (0.18.9). */
data class ChatPickerRow(
    val kind: Kind,
    val title: String,
    val subtitle: String,
    /** True for the chat the gadget currently talks to. */
    val selected: Boolean,
    /** Target chat id for MAIN/CHAT rows ("" = main). */
    val chatId: String = ""
) {
    enum class Kind { MAIN, CHAT, REFRESH, MANUAL }
}

/**
 * Picker rows in display order: main chat, imported side
 * chats, then the two actions (refresh via Muse, manual
 * UUID entry). Exactly one of MAIN/CHAT is selected when
 * the current id is main or in the list; a manually entered
 * id outside the list selects none (the manual row's
 * subtitle then shows its short id).
 */
object ChatPickerRows {
    fun build(
        entries: List<SideChatEntry>, currentId: String
    ): List<ChatPickerRow> {
        val rows = ArrayList<ChatPickerRow>()
        rows.add(
            ChatPickerRow(
                ChatPickerRow.Kind.MAIN, "メイン",
                if (currentId.isEmpty()) "現在地" else "メインの会話",
                selected = currentId.isEmpty(), chatId = ""
            )
        )
        for (e in entries) {
            val selected = e.id == currentId
            rows.add(
                ChatPickerRow(
                    ChatPickerRow.Kind.CHAT, e.name,
                    if (selected) "現在地" else SideChatId.label(e.id),
                    selected = selected, chatId = e.id
                )
            )
        }
        rows.add(
            ChatPickerRow(
                ChatPickerRow.Kind.REFRESH, "一覧を更新",
                "Museに依頼して更新", selected = false
            )
        )
        val manualKnown = currentId.isEmpty() ||
            entries.any { it.id == currentId }
        rows.add(
            ChatPickerRow(
                ChatPickerRow.Kind.MANUAL, "UUIDを手入力…",
                if (manualKnown) "session_idを貼り付け"
                else "現在地: ${SideChatId.label(currentId)}",
                selected = false
            )
        )
        return rows
    }
}

/**
 * Settings selection lists (0.18.10): the settings rows
 * that used to cycle to the next value on every tap
 * (reply font size, TTS on/off, speak-all, engine, system
 * voice, pitch, rate) now open a full-screen list like
 * the chat picker / NFC list (0.18.9), one row per choice
 * with a check on the current value, so the choices are
 * visible instead of discovered by tapping through.
 * Voice / pitch / rate stay open after a tap so several
 * can be auditioned in a row (each tap previews a sample);
 * the rest apply and return to settings.
 */
enum class SettingChoiceKind(
    val titleJa: String,
    /** Stay open after applying (auditioning). */
    val stayOpen: Boolean
) {
    // Connection actions (0.18.11): service start/stop and
    // Wi-Fi session start used to be bare buttons / an
    // immediate-action row in settings; they now open the
    // same full-screen list as every other setting.
    SERVICE("サービス", false),
    WIFI_SESSION("Wi-Fiセッション", false),
    REPLY_FONT_SIZE("返信文字サイズ", false),
    TTS_ENABLED("読み上げ（TTS）", false),
    SPEAK_ALL("全返信を読み上げ", false),
    TTS_ENGINE("読み上げエンジン", false),
    TTS_VOICE("システム声", true),
    TTS_PITCH("声の高さ", true),
    TTS_RATE("読み上げ速度", true),
    // Manual system-TTS maintenance (0.20.18, record
    // 121): reconnect the engine / refetch its voice
    // list on demand, for when the automatic rebind
    // (issue #1) and init-timeout fallback (record 110)
    // are not enough. Stays open so the result (Toast)
    // and the refreshed status subtitle are visible.
    TTS_MAINTENANCE("TTS再接続・音声リスト", true),
    // ON/OFF rows that used to toggle on the settings row
    // itself (0.18.25, record 87): a scroll mis-tap could
    // silently flip them (the upside-down setting was
    // found OFF with no memory of changing it, record
    // 86), so they open the same choice list as TTS on/off.
    UPSIDE_ENABLED("逆さ演出", false),
    REON_MONITORING("温湿度の監視", false),
    // Bubble auto-hide delay (0.19.0, record 88/89).
    BUBBLE_TIMEOUT("フキダシ表示時間", false),
    // Screensaver start delay (0.20.19, record 122).
    SCREENSAVER_DELAY("スクリーンセーバー開始まで", false),
    // BT remote-shutter standby wake lock (0.20.13,
    // record 116): off / USB power only / always.
    BT_SHUTTER_WAKE("リモコンシャッター待機", false),
    // BT earphone double-tap left/right swap (0.20.16,
    // record 119).
    BT_EARPHONE_SWAP("イヤホンボタン左右", false)
}

/** One row of a settings selection list (0.18.10). */
data class SettingChoiceRow(
    val title: String,
    val subtitle: String,
    /** True for the currently effective value. */
    val selected: Boolean,
    /** Encoded choice (pref value / name / step / on-off). */
    val value: String
)

/**
 * Row builders for [SettingChoiceKind]. Exactly one row is
 * selected, except voice with no known voices (empty list:
 * the caller shows guidance + retry instead).
 */
object SettingChoiceRows {
    /**
     * Gadget service start/stop (0.18.11): the checked row
     * is the current state, like ON/OFF. Tapping the checked
     * row is a no-op in the caller (no double bind / stop).
     */
    fun service(running: Boolean): List<SettingChoiceRow> = listOf(
        SettingChoiceRow(
            "開始", "ガジェットサービスを常駐させる",
            running, "start"
        ),
        SettingChoiceRow(
            "停止", "常駐をやめる（接続も切れる）",
            !running, "stop"
        )
    )

    /**
     * Wi-Fi session (0.18.11): there is no manual stop (the
     * supervisor owns reconnect; forget/unpair stops it),
     * so this is a single honest action row instead of a
     * fake on/off. Checked while connected; tapping then
     * asks the supervisor to reconnect. The subtitle is
     * the structured-state summary (record 83 #6):
     * reconnecting shows attempt / reason / next retry,
     * disconnected shows why, instead of a bare
     * "start the session" that hid a DNS failure.
     */
    fun wifiSession(
        state: WifiLinkState
    ): List<SettingChoiceRow> {
        val up = state is WifiLinkState.Up
        return listOf(
            SettingChoiceRow(
                if (up) "再接続する" else "接続する",
                WifiLinkStates.summaryJa(state),
                up, "start"
            )
        )
    }

    fun fontSize(current: ReplyFontSize): List<SettingChoiceRow> =
        ReplyFontSize.values().map { size ->
            SettingChoiceRow(
                title = size.labelJa,
                subtitle = "${size.textSp.toInt()}sp" +
                    if (size == ReplyFontSize.SMALL) "（既定）" else "",
                selected = size == current,
                value = size.prefValue
            )
        }

    fun onOff(
        current: Boolean,
        onSubtitle: String,
        offSubtitle: String
    ): List<SettingChoiceRow> = listOf(
        SettingChoiceRow("ON", onSubtitle, current, "on"),
        SettingChoiceRow("OFF", offSubtitle, !current, "off")
    )

    fun engine(current: String?): List<SettingChoiceRow> {
        val cur = SanottsPrefs.normalizeEngine(current)
        return listOf(
            SettingChoiceRow(
                SanottsPrefs.labelFor(SanottsPrefs.ENGINE_SYSTEM),
                "端末の読み上げ（Google TTSなど）",
                cur == SanottsPrefs.ENGINE_SYSTEM,
                SanottsPrefs.ENGINE_SYSTEM
            ),
            SettingChoiceRow(
                SanottsPrefs.labelFor(SanottsPrefs.ENGINE_SANOTTS),
                "端末内合成（つくよみちゃん）",
                cur == SanottsPrefs.ENGINE_SANOTTS,
                SanottsPrefs.ENGINE_SANOTTS
            )
        )
    }

    /**
     * Default voice first, then the engine's Japanese
     * voices in stable order. A stored name the engine no
     * longer offers resolves to (and checks) the default.
     * Empty [jaVoiceNames] = engine reported no Japanese
     * voices (record 83 low): the default row alone is
     * still offered, so 「既定」 stays selectable instead
     * of an empty / forever-loading list. (Not-known-yet
     * is the caller's null, handled before this.)
     */
    fun voice(
        currentName: String?,
        jaVoiceNames: List<String>
    ): List<SettingChoiceRow> {
        val resolved = SystemTtsPrefs.resolveVoice(
            currentName, jaVoiceNames
        )
        val storedMissing = !currentName.isNullOrEmpty() &&
            resolved == null
        return SystemTtsPrefs.voiceOptions(jaVoiceNames).map { name ->
            SettingChoiceRow(
                title = SystemTtsPrefs.voiceLabel(name),
                subtitle = when {
                    name != null -> name
                    storedMissing ->
                        "エンジン既定（保存済みの声が一覧にありません）"
                    else -> "エンジン既定"
                },
                selected = name == resolved,
                value = name ?: ""
            )
        }
    }

    /**
     * Manual TTS maintenance actions (record 121): two
     * honest action rows like wifiSession, neither
     * checked (they are verbs, not a state). [status] is
     * the current engine/voice summary shown under the
     * reconnect row so the effect is visible after the
     * list rebuilds.
     */
    fun ttsMaintenance(status: String): List<SettingChoiceRow> =
        listOf(
            SettingChoiceRow(
                "TTSエンジンを再接続する",
                "現在: $status",
                false, "reconnect"
            ),
            SettingChoiceRow(
                "音声リストを再取得する",
                "エンジンの声一覧を取り直して「システム声」に反映",
                false, "refresh_voices"
            )
        )

    fun btShutterWake(
        current: BtShutter.WakeMode
    ): List<SettingChoiceRow> =
        BtShutter.WakeMode.values().map { mode ->
            SettingChoiceRow(
                title = mode.labelJa,
                subtitle = when (mode) {
                    BtShutter.WakeMode.OFF ->
                        "画面オフではリモコンが効かない"
                    BtShutter.WakeMode.USB_ONLY ->
                        "給電中だけ画面オフでも起こせる（既定）"
                    BtShutter.WakeMode.ALWAYS ->
                        "常時起こせる（電池を消費）"
                },
                selected = mode == current,
                value = mode.prefValue
            )
        }

    fun btEarphoneSwap(swapped: Boolean): List<SettingChoiceRow> =
        listOf(
            SettingChoiceRow(
                title = "通常",
                subtitle = "右2回=停止/キャンセル、左2回=写真（既定）",
                selected = !swapped,
                value = "normal"
            ),
            SettingChoiceRow(
                title = "左右入れ替え",
                subtitle = "右2回=写真、左2回=停止/キャンセル",
                selected = swapped,
                value = "swapped"
            )
        )

    fun bubbleTimeout(currentSec: Int): List<SettingChoiceRow> =
        BubbleTimeout.CHOICES_SEC.map { sec ->
            SettingChoiceRow(
                if (sec == 0) "消さない" else "${sec}秒",
                when {
                    sec == BubbleTimeout.DEFAULT_SEC -> "既定"
                    sec == 0 -> "次のターンまで表示"
                    else -> "操作がなくなってから"
                },
                sec == BubbleTimeout.normalize(currentSec),
                sec.toString()
            )
        }

    fun screensaverDelay(currentSec: Int): List<SettingChoiceRow> =
        ScreensaverDelay.CHOICES_SEC.map { sec ->
            SettingChoiceRow(
                ScreensaverDelay.labelJa(sec),
                when {
                    sec == ScreensaverDelay.DEFAULT_SEC -> "既定"
                    sec == 0 -> "時計画面にしない"
                    else -> "操作がなくなってから"
                },
                sec == ScreensaverDelay.normalize(currentSec),
                sec.toString()
            )
        }

    fun pitch(current: Float): List<SettingChoiceRow> {
        val cur = SystemTtsPrefs.normalizePitch(current)
        return SystemTtsPrefs.PITCH_STEPS.map { step ->
            SettingChoiceRow(
                SystemTtsPrefs.labelFor(step),
                when {
                    step < 1.0f -> "低め"
                    step > 1.0f -> "高め"
                    else -> "標準"
                },
                step == cur, step.toString()
            )
        }
    }

    fun rate(current: Float): List<SettingChoiceRow> {
        val cur = SystemTtsPrefs.normalizeRate(current)
        return SystemTtsPrefs.RATE_STEPS.map { step ->
            SettingChoiceRow(
                SystemTtsPrefs.labelFor(step),
                when {
                    step < 1.0f -> "ゆっくり"
                    step > 1.0f -> "速い"
                    else -> "標準"
                },
                step == cur, step.toString()
            )
        }
    }
}

/**
 * Connection-section summaries (0.18.11): SDK token,
 * service and Wi-Fi session rows in settings now read
 * like every other row — title + short Japanese summary +
 * chevron, detail on tap. The token summary carries the
 * length only, never the value (same rule as the logs).
 */
object ConnectionSettings {
    /** Settings summary for the stored SDK token. */
    fun tokenSummary(storedLength: Int?): String =
        if (storedLength == null || storedLength <= 0) "未設定"
        else "設定済み（長さ $storedLength）"

    /** Settings summary for the gadget service. */
    fun serviceSummary(running: Boolean): String =
        if (running) "開始中" else "停止中"

    /**
     * Guidance on the token entry screen: current state
     * (length only) and where the value goes. Saving works
     * with the service stopped too (written to the same
     * store the runtime reads at start).
     */
    fun tokenInputNote(
        storedLength: Int?, serviceRunning: Boolean
    ): String =
        "現在: ${tokenSummary(storedLength)}\n\n" +
            "gadgets.muse.ai で発行した SDK トークン" +
            "（mgst_...）を貼り付けて保存してください。" +
            "入力欄は伏せ字表示で、値は画面・ログに" +
            "出しません。" +
            if (serviceRunning) ""
            else "\n\nサービス停止中でも保存できます" +
                "（次回開始時に使われます）。"
}

/** Pager pages (0.18.0): [menu | main | settings]. */
enum class UiPage { MENU, MAIN, SETTINGS }

/**
 * Horizontal-flick pager (0.18.0). A flick counts only when
 * horizontal travel is at least [MIN_TRAVEL_PX] (caller
 * passes dp-scaled value via minTravelPx) and at least twice
 * the vertical travel, so vertical scrolls (settings/history),
 * taps (reply->history, avatar touch) and long-press copy
 * are never stolen. Left flick (dx<0) moves to the page on
 * the right; ends do not wrap.
 */
object PagerPolicy {
    fun target(
        current: UiPage, dxPx: Float, dyPx: Float, minTravelPx: Float
    ): UiPage? {
        val adx = kotlin.math.abs(dxPx)
        if (adx < minTravelPx) return null
        if (adx < 2f * kotlin.math.abs(dyPx)) return null
        val pages = UiPage.values()
        val next = current.ordinal + if (dxPx < 0) 1 else -1
        return pages.getOrNull(next)
    }

    /** Reply arrived off-main: stay, show badge (owner choice). */
    fun badgeOnReply(current: UiPage): Boolean = current != UiPage.MAIN
}

/**
 * Main-screen bubbles (0.19.0, record 88): idle centers the
 * avatar; a transcript / reply (or an active state) moves it
 * up and shows separate user/reply bubbles. Bubbles hide
 * after [DEFAULT_SEC] without interaction (configurable,
 * 0 = never), returning the avatar to center.
 */
object BubbleTimeout {
    const val DEFAULT_SEC = 10
    val CHOICES_SEC = listOf(5, 10, 20, 30, 60, 0)
    fun normalize(sec: Int): Int =
        if (sec in CHOICES_SEC) sec else DEFAULT_SEC
    fun labelJa(sec: Int): String =
        if (normalize(sec) == 0) "消さない" else "${normalize(sec)}秒"
    /**
     * Keep the auto-hide clock at zero while anything is
     * going on (record 114): bubbles only hide while idle,
     * but the stamp used to date from when they were shown,
     * so a reply read aloud for longer than the timeout
     * vanished the instant speech ended and the state fell
     * back to idle. Refreshing while non-idle makes the
     * configured delay run from the end of the activity
     * (speech included), as intended.
     */
    fun refreshWhileActive(
        state: AvatarState, bubblesShowing: Boolean
    ): Boolean = bubblesShowing && state != AvatarState.IDLE

    /** Hide when idle, bubbles up, and the delay elapsed. */
    fun shouldHide(
        timeoutSec: Int, idle: Boolean, bubblesShowing: Boolean,
        nowMs: Long, lastActivityMs: Long
    ): Boolean {
        val sec = normalize(timeoutSec)
        return sec > 0 && idle && bubblesShowing &&
            nowMs - lastActivityMs >= sec * 1000L
    }
}

object MainScreenMode {
    /**
     * Centered avatar while quiet with no bubbles, and
     * while recording (0.19.1, owner request: starting a
     * recording from idle must not move the avatar up;
     * voice start clears the bubbles, so nothing is
     * hidden). Bubbles showing still wins, so a reply
     * arriving mid-recording moves it up as before.
     */
    fun centered(
        runtimeState: AvatarState, bubblesShowing: Boolean,
        pairingConfirm: Boolean
    ): Boolean = !bubblesShowing && !pairingConfirm &&
        (runtimeState == AvatarState.IDLE ||
            runtimeState == AvatarState.DARK ||
            runtimeState == AvatarState.WORKING ||
            runtimeState == AvatarState.RECORDING)
    /** Camera button large only in the centered layout. */
    fun cameraLarge(centered: Boolean): Boolean = centered
}

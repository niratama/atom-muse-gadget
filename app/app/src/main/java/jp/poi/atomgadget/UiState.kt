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
 * Side-chat list import (0.14.4; command transport
 * 0.20.34, record 137). The protocol has no chat-list
 * endpoint, so Muse pushes the list with the
 * display.chats invoke ([ChatListCommand]); the hourly
 * kiosk-sync check and the on-device refresh request
 * both end in that invoke, so no JSON rides in chat
 * history any more. [parseReply] stays as a fallback
 * for a reply that still carries the old JSON array:
 * every '[' is tried as an array start (balanced scan
 * respecting strings), the first candidate that parses
 * into valid entries wins. Entries need a UUID id
 * (SideChatId rules); name falls back to the short id.
 * Duplicates by id are dropped, order preserved, cap 64.
 */
object SideChatList {
    const val MAX_ENTRIES = 64

    /**
     * Dedicated marker chat for list requests (0.20.20,
     * record 123/124; request channel + badge marker
     * since 0.20.34, record 137): the on-device refresh
     * request and the hourly marker message live in
     * their own side chat instead of polluting the
     * conversation chat, and its position in the
     * update-ordered chat list is the badge check's
     * marker. Until 0.20.34 its id was a compiled-in
     * constant (record 124 decision), which only works
     * for the owner who created that chat; since
     * 0.20.35 (record 138) Muse sends it once as
     * display.chats marker_chat_id and the device
     * persists it under this prefs key. The runtime
     * temporarily retargets the subscription to this
     * chat while a refresh turn runs and restores it
     * at turn end; the reply is never shown or spoken.
     * Excluded from picker rows and display.chats
     * imports. Unconfigured (fresh install, or before
     * the first sync after upgrading): refresh
     * requests go to the current chat with the setup
     * prompt instead.
     */
    const val MARKER_CHAT_PREF = "marker_chat_id"

    /** Stored marker id, canonical UUID only, else null. */
    fun normalizeMarkerId(stored: String?): String? {
        val id = stored?.trim() ?: return null
        val normalized = SideChatId.normalize(id) ?: return null
        return if (normalized.isNotEmpty() &&
            id == normalized
        ) normalized else null
    }

    /** Refresh request text; setup form when unconfigured. */
    fun prompt(markerConfigured: Boolean): String =
        if (markerConfigured) {
            "Atom Gadgetへ display.chats コマンドで" +
                "サイドチャット一覧を送って。chatsには" +
                "アーカイブ済みを除く全サイドチャットを" +
                "更新順に [{name, id}] で入れ、badgeは" +
                "付けないで。このチャット自体は除いて。" +
                "marker_chat_idにはこのチャットのidを" +
                "入れて。返信は短く一言だけにして"
        } else {
            "Atom Gadgetの初期設定をして。device.helpの" +
                "setupの手順どおり、専用のマーカー用" +
                "サイドチャットを作って、display.chats" +
                "コマンドで一覧（アーカイブ済みを除く全" +
                "サイドチャットを更新順に [{name, id}]、" +
                "badgeなし）と marker_chat_id（その" +
                "チャットのid）を送って。返信は短く" +
                "一言だけにして"
        }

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
    val chatId: String = "",
    /** New-activity dot (0.20.21, stage 3): point only. */
    val badge: Boolean = false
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
        entries: List<SideChatEntry>, currentId: String,
        badges: Set<String> = emptySet(),
        markerChatId: String? = null
    ): List<ChatPickerRow> {
        // Order (0.20.21, stage 2): selected first, then
        // badged chats, then the imported JSON order
        // (measured 2026-12-25 to be roughly update
        // order). Main is not in the JSON; within one
        // rank it keeps its old head position. The sort
        // is stable, so JSON order survives inside a rank.
        data class Candidate(
            val row: ChatPickerRow, val index: Int
        )
        val candidates = ArrayList<Candidate>()
        candidates.add(Candidate(
            ChatPickerRow(
                ChatPickerRow.Kind.MAIN, "メイン",
                when {
                    currentId.isEmpty() -> "現在地"
                    "" in badges -> "新着あり"
                    else -> "メインの会話"
                },
                selected = currentId.isEmpty(), chatId = "",
                badge = "" in badges && currentId.isNotEmpty()
            ), -1
        ))
        entries.forEachIndexed { i, e ->
            // The marker chat is machinery, not a
            // conversation target (0.20.20).
            if (e.id == markerChatId) {
                return@forEachIndexed
            }
            val selected = e.id == currentId
            val badge = e.id in badges && !selected
            candidates.add(Candidate(
                ChatPickerRow(
                    ChatPickerRow.Kind.CHAT, e.name,
                    when {
                        selected -> "現在地"
                        badge -> "新着あり"
                        else -> SideChatId.label(e.id)
                    },
                    selected = selected, chatId = e.id,
                    badge = badge
                ), i
            ))
        }
        fun rank(row: ChatPickerRow): Int = when {
            row.selected -> 0
            row.badge -> 1
            else -> 2
        }
        val rows = candidates
            .sortedWith(compareBy(
                { rank(it.row) }, { it.index }
            ))
            .map { it.row }
            .toMutableList()
        rows.add(
            ChatPickerRow(
                ChatPickerRow.Kind.REFRESH, "一覧を更新",
                "Museに依頼して更新", selected = false
            )
        )
        val manualKnown = currentId.isEmpty() ||
            entries.any {
                it.id == currentId &&
                    it.id != markerChatId
            }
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
 * Chat badges (0.20.21, UI reorg stage 3): a point-only
 * "this chat moved since you last looked" mark per chat,
 * set by the display.badge invoke (the hourly kiosk-sync
 * run compares the chat list order against the dedicated
 * list chat and badges everything above it) and cleared
 * when the chat is opened on the device. No counts (the
 * app/Web show none either, 2026-12-23 decision). The
 * set persists in ui prefs so it survives restart and
 * screen-off; "" is the main chat. Pure transitions so
 * the rules are unit-tested; the runtime owns storage,
 * the LED notification and the invoke plumbing.
 */
object ChatBadges {
    const val COMMAND = "display.badge"
    const val MAX_BADGES = 64

    /**
     * Badge dot colour (0.20.22): blue, matching the
     * Web new-activity dot (owner request 2026-12-26).
     * Shared by the list row, the page marker and the
     * notification LED so all three read as one signal.
     */
    const val COLOR_ARGB = 0xFF1D9BF0.toInt()

    /** Parsed display.badge params. */
    data class Request(val chatId: String, val clear: Boolean)

    /**
     * Params: chat_id (required string, "" = main),
     * clear (optional bool, default false). A name may
     * ride along for the caller's sake; it is neither
     * stored nor logged. Null = invalid request.
     */
    fun parseRequest(params: Map<String, Any?>): Request? {
        val raw = params["chat_id"] as? String ?: return null
        val chatId = SideChatId.normalize(raw) ?: return null
        // normalize extracts a UUID from pasted text; an
        // invoke must name the chat exactly (or ""), so
        // reject anything that is not already canonical.
        if (raw.trim() != chatId) return null
        val clear = when (val v = params["clear"]) {
            null -> false
            is Boolean -> v
            else -> return null
        }
        return Request(chatId, clear)
    }

    /**
     * Apply one request. The currently open chat never
     * carries a badge (it is being looked at); a set
     * request for it also drops any stale mark.
     */
    fun apply(
        current: Set<String>, request: Request,
        currentChatId: String
    ): Set<String> {
        val next = LinkedHashSet(current)
        if (request.clear || request.chatId == currentChatId) {
            next.remove(request.chatId)
        } else if (next.size < MAX_BADGES ||
            request.chatId in next
        ) {
            next.add(request.chatId)
        }
        return next
    }

    /**
     * Apply a display.chats badge update (0.20.34):
     * badge=true entries (plus main_badge) are added,
     * never cleared by absence -- opening a chat on the
     * device is what clears, and the hourly sender only
     * flags newly moved chats, so a cleared badge is
     * not re-added. Badges for chats no longer in the
     * list are pruned (archived/deleted chats must not
     * hold the LED on); the open chat never carries one.
     */
    fun applyList(
        current: Set<String>, request: ChatListCommand.Request,
        currentChatId: String
    ): Set<String> {
        val known = request.entries.map { it.id }.toSet() + ""
        val next = LinkedHashSet(current.filter { it in known })
        for (id in request.badgeIds) {
            if (id != currentChatId &&
                (next.size < MAX_BADGES || id in next)
            ) {
                next.add(id)
            }
        }
        if (request.mainBadge && currentChatId.isNotEmpty() &&
            (next.size < MAX_BADGES || "" in next)
        ) {
            next.add("")
        }
        next.remove(currentChatId)
        return next
    }

    /** Opening a chat clears its badge. */
    fun clearedOnOpen(
        current: Set<String>, chatId: String
    ): Set<String> =
        if (chatId in current) current - chatId else current

    /** Persisted form: JSON array of chat ids ("" = main). */
    fun encode(badges: Set<String>): String =
        MiniJson.stringify(badges.toList())

    fun decodeStored(text: String?): Set<String> {
        if (text.isNullOrEmpty()) return emptySet()
        val list = try {
            MiniJson.parse(text) as? List<*>
        } catch (_: Exception) {
            null
        } ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (item in list) {
            val id = item as? String ?: continue
            if (id.isEmpty() ||
                SideChatId.isValidStored(id)
            ) {
                out.add(id.lowercase())
            }
            if (out.size >= MAX_BADGES) break
        }
        return out
    }

    /** commands_v2 declaration for display.badge. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Mark a chat as having new activity on this " +
            "device: a dot in the chat list plus the " +
            "notification LED. Point only, no count. " +
            "Opening the chat on the device clears it; " +
            "the currently open chat is never badged.",
        "required" to linkedMapOf(
            "chat_id" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Chat id to badge (empty string = main chat)"
            )
        ),
        "optional" to linkedMapOf(
            "clear" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "True removes the badge instead of setting it"
            ),
            "name" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Chat name for the caller's records; " +
                    "not stored or shown by the device"
            )
        ),
        "timeout_ms" to 5000
    )
}

/**
 * display.chats invoke (0.20.34, record 137): Muse
 * pushes the side-chat list to the device instead of
 * the device asking for a JSON reply in chat (the
 * owner's 2026-12-26 observation that the list could
 * ride the command path like display.badge does).
 * Params: chats (required array of {name, id, badge?}
 * in update order, archived excluded by the sender),
 * main_badge (optional bool). badge=true is additive
 * only (see ChatBadges.applyList); the sender flags
 * only newly moved chats. The dedicated list chat is
 * dropped if present. Strict validation: any malformed
 * entry rejects the whole invoke, so a half-parsed
 * list never replaces the stored one. Pure so the
 * rules are unit-tested; the runtime owns storage,
 * the LED and the alert.
 */
object ChatListCommand {
    const val COMMAND = "display.chats"

    data class Request(
        val entries: List<SideChatEntry>,
        val badgeIds: Set<String>,
        val mainBadge: Boolean,
        /** Marker chat id to persist (0.20.35), if sent. */
        val markerChatId: String? = null
    )

    fun parseRequest(
        params: Map<String, Any?>,
        storedMarkerId: String? = null
    ): Request? {
        val raw = params["chats"] as? List<*> ?: return null
        if (raw.isEmpty()) return null
        val mainBadge = when (val v = params["main_badge"]) {
            null -> false
            is Boolean -> v
            else -> return null
        }
        val markerChatId = when (
            val v = params["marker_chat_id"]
        ) {
            null -> null
            is String -> SideChatList.normalizeMarkerId(v)
                ?: return null
            else -> return null
        }
        val seen = HashSet<String>()
        val entries = ArrayList<SideChatEntry>()
        val badgeIds = LinkedHashSet<String>()
        for (item in raw) {
            val map = item as? Map<*, *> ?: return null
            val rawId = map["id"] as? String ?: return null
            val id = SideChatId.normalize(rawId) ?: return null
            // Canonical ids only, like display.badge:
            // an invoke names chats exactly.
            if (id.isEmpty() || rawId.trim() != id) return null
            val badge = when (val v = map["badge"]) {
                null -> false
                is Boolean -> v
                else -> return null
            }
            if (id == markerChatId ||
                id == storedMarkerId
            ) continue
            if (!seen.add(id)) continue
            val name = (map["name"] as? String)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: SideChatId.label(id)
            entries.add(SideChatEntry(name.take(80), id))
            if (badge) badgeIds.add(id)
            if (entries.size >= SideChatList.MAX_ENTRIES) break
        }
        if (entries.isEmpty()) return null
        return Request(
            entries, badgeIds, mainBadge, markerChatId
        )
    }

    /** commands_v2 declaration for display.chats. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Replace this device's side-chat list. Send " +
            "all non-archived side chats in update order; " +
            "the device shows selected first, then badged, " +
            "then this order. badge=true on an entry (or " +
            "main_badge for the main chat) adds a " +
            "new-activity dot plus the notification LED; " +
            "it never clears one -- opening the chat on " +
            "the device does. Flag only newly moved chats.",
        "required" to linkedMapOf(
            "chats" to linkedMapOf(
                "type" to "array",
                "description" to
                    "Array of {name, id, badge?} objects: " +
                    "side chat name and chat id, optional " +
                    "badge boolean"
            )
        ),
        "optional" to linkedMapOf(
            "main_badge" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "True badges the main chat as newly moved"
            ),
            "marker_chat_id" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Dedicated marker side chat id; the " +
                    "device stores it for list-refresh " +
                    "requests (see device.help setup). " +
                    "Send it on every call."
            )
        ),
        "timeout_ms" to 5000
    )
}

/**
 * Badge alert mode setting (0.20.21 stored dummy;
 * made real in 0.20.23 with the silent-mode audio
 * rework, record 126): on a newly set badge, LED only,
 * LED + vibrate, or LED + sound. In silent (manner)
 * mode the sound choice degrades to vibration when
 * the silent-mode behaviour follows the ringer.
 */
object BadgeAlertMode {
    const val LED = "led"
    const val LED_VIBRATE = "led_vibrate"
    const val LED_SOUND = "led_sound"
    val CHOICES = listOf(LED, LED_VIBRATE, LED_SOUND)
    fun normalize(value: String?): String =
        if (value in CHOICES) value!! else LED
    fun labelJa(value: String?): String = when (normalize(value)) {
        LED_VIBRATE -> "LED＋バイブ"
        LED_SOUND -> "LED＋音"
        else -> "LEDのみ"
    }
}

/**
 * Silent-mode (manner) audio policy + earphone routing
 * choices (0.20.23, record 126). Pure: the runtime
 * feeds it the AudioManager ringer mode and the device
 * types present, and acts on the decision.
 *
 * Behaviour setting: EARPHONE (default since
 * 0.20.33, record 136) sounds while a wired or BT
 * earphone is connected even in manner mode -- the
 * sound stays in the earphone, not the room -- and
 * vibrates otherwise; FOLLOW silences reply speech,
 * beeps and badge sound while the ringer is
 * vibrate/silent and vibrates instead; ALWAYS keeps
 * sounding (the pre-0.20.23 behaviour). Alarms always
 * sound regardless — an explicit alarm must not be
 * swallowed by manner mode (the owner can still stop
 * it with PTT / the earphone button).
 */
object AudioPolicy {
    const val FOLLOW = "follow"
    const val EARPHONE = "earphone"
    const val ALWAYS = "always"
    val BEHAVIORS = listOf(EARPHONE, FOLLOW, ALWAYS)
    fun normalizeBehavior(value: String?): String =
        if (value in BEHAVIORS) value!! else EARPHONE
    fun behaviorLabelJa(value: String?): String =
        when (normalizeBehavior(value)) {
            ALWAYS -> "マナーでも鳴らす"
            FOLLOW -> "マナーに従う"
            else -> "イヤホン接続中は鳴らす（既定）"
        }

    // AudioManager ringer modes, as literals to stay
    // pure JVM: SILENT=0, VIBRATE=1, NORMAL=2.
    const val RINGER_SILENT = 0
    const val RINGER_VIBRATE = 1
    const val RINGER_NORMAL = 2

    fun ringerLabelJa(ringerMode: Int): String =
        when (ringerMode) {
            RINGER_SILENT -> "サイレント"
            RINGER_VIBRATE -> "バイブ"
            else -> "通常"
        }

    enum class SoundKind { SPEECH, BEEP, BADGE, ALARM }
    enum class Decision { SOUND, VIBRATE }

    fun decide(
        kind: SoundKind, ringerMode: Int,
        behavior: String?,
        earphoneConnected: Boolean = false
    ): Decision {
        if (kind == SoundKind.ALARM) return Decision.SOUND
        if (ringerMode == RINGER_NORMAL) {
            return Decision.SOUND
        }
        return when (normalizeBehavior(behavior)) {
            ALWAYS -> Decision.SOUND
            // 0.20.33 (record 136): with an earphone
            // connected the sound does not reach the
            // room, so manner mode need not silence
            // it (2026-12-26 18:07 owner request,
            // after wired earphones also stayed
            // silent in manner mode). Badge sound
            // follows the same rule.
            EARPHONE -> if (earphoneConnected) {
                Decision.SOUND
            } else {
                Decision.VIBRATE
            }
            else -> Decision.VIBRATE
        }
    }

    // AudioDeviceInfo types, literals (pure JVM):
    // WIRED_HEADSET=3, WIRED_HEADPHONES=4,
    // BLUETOOTH_SCO=7, BLUETOOTH_A2DP=8, BUILTIN_MIC=15.
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_WIRED_HEADPHONES = 4
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_BUILTIN_MIC = 15

    /** Output types that keep sound off the speaker. */
    fun isEarphoneOutputType(type: Int): Boolean =
        type == TYPE_WIRED_HEADSET ||
            type == TYPE_WIRED_HEADPHONES ||
            type == TYPE_BLUETOOTH_SCO ||
            type == TYPE_BLUETOOTH_A2DP

    enum class MicRoute { WIRED, BT_SCO, BUILTIN }

    /**
     * Recording mic choice: a wired headset mic wins
     * (proven path, no link setup), then the BT
     * earphone mic over SCO when the setting allows
     * and a BT audio device is present, else builtin.
     * SCO needs the link brought up at record start,
     * so it is only chosen when explicitly enabled.
     */
    fun micRoute(
        wiredMicPresent: Boolean,
        btAudioPresent: Boolean,
        btMicEnabled: Boolean,
        scoAvailableOffCall: Boolean
    ): MicRoute = when {
        wiredMicPresent -> MicRoute.WIRED
        btAudioPresent && btMicEnabled &&
            scoAvailableOffCall -> MicRoute.BT_SCO
        else -> MicRoute.BUILTIN
    }

    /**
     * Preferred output type for our own AudioTracks
     * (beeps, sanoTTS): pin to A2DP when a BT earphone
     * is present and nothing wired is plugged in, so
     * the sound cannot fall back to the loudspeaker
     * (2026-12-23 report: TTS from the speaker with BT
     * earphones connected). Null = system default
     * (wired / speaker), which already routes right.
     */
    fun preferredOutputType(
        wiredPlugged: Boolean, btA2dpPresent: Boolean
    ): Int? = if (!wiredPlugged && btA2dpPresent) {
        TYPE_BLUETOOTH_A2DP
    } else {
        null
    }

    /**
     * Beep output while the SCO link is up (0.20.27,
     * record 130): A2DP is suspended during SCO, so
     * the start beep pinned to A2DP (record 126)
     * never reached the earphone (2026-12-26 16:40
     * report; log showed beep routed=bluetooth-a2dp
     * with SCO connected, while the stop beep after
     * SCO teardown used the same pin and was the
     * audible one). During SCO the beep must ride
     * the SCO downlink instead.
     */
    fun beepOutputType(
        wiredPlugged: Boolean, btA2dpPresent: Boolean,
        scoConnected: Boolean
    ): Int? = if (scoConnected && !wiredPlugged) {
        TYPE_BLUETOOTH_SCO
    } else {
        preferredOutputType(wiredPlugged, btA2dpPresent)
    }

    /** SCO downlink is 8 kHz mono; render beeps so. */
    fun beepSampleRateHz(scoConnected: Boolean): Int =
        if (scoConnected) 8_000 else 44_100

    // AudioAttributes usages, literals (pure JVM):
    // USAGE_MEDIA=1, USAGE_VOICE_COMMUNICATION=2.
    const val USAGE_MEDIA = 1
    const val USAGE_VOICE_COMMUNICATION = 2

    /**
     * Badge sound playback usage (0.20.45, record
     * 149 follow-up): the sound itself is the system
     * default notification sound, but we play it
     * ourselves under the existing manner/earphone
     * decision instead of putting it on the LED
     * channel. Channel sound would ring on every
     * notification re-post (badge change, service
     * start) and let the system ringer override the
     * earphone-connected manner rule. Media usage
     * matches the previous badge beep (media volume,
     * A2DP pin); during SCO it rides the voice-
     * communication downlink like the beeps.
     */
    fun badgeSoundUsage(scoConnected: Boolean): Int =
        if (scoConnected) USAGE_VOICE_COMMUNICATION
        else USAGE_MEDIA

    /** Badge sound output pin: same routing as beeps. */
    fun badgeSoundOutputType(
        wiredPlugged: Boolean, btA2dpPresent: Boolean,
        scoConnected: Boolean
    ): Int? = beepOutputType(
        wiredPlugged, btA2dpPresent, scoConnected
    )

    /**
     * SCO link dropped while we wanted it up and a
     * toggle recording is running (0.20.25, record
     * 128): during SCO the earphone's 1-press is an
     * HFP hangup (EVENT_TYPE_HANGUP_CALL in the
     * 2026-12-26 dumpsys), never a MEDIA_PLAY, so
     * the link drop itself is the toggle-stop click.
     * Our own stopBtSco clears scoWanted first, and
     * NEXT-cancel ends the toggle before stopping
     * SCO, so neither trips this.
     */
    fun scoHangupEndsToggle(
        scoWanted: Boolean, toggleRecording: Boolean
    ): Boolean = scoWanted && toggleRecording

    /**
     * Capture sample rate for a mic route. History:
     * SCO at 16 kHz + VOICE_COMMUNICATION was
     * near-silent (record 129), 8 kHz +
     * VOICE_COMMUNICATION starved at ratio
     * 0.24-0.29 (record 130), 8 kHz + MIC improved
     * to 0.45 but still dropped the tail
     * (record 131), and adding audio focus did
     * not help (0.35 on 2026-12-26 17:08,
     * record 132). The untested combination is
     * 16 kHz + MIC: WBS/mSBC is negotiated, so
     * the native SCO stream is 16 kHz and the
     * 8 kHz recorder may be what starves on this
     * MTK HAL. All routes record 16 kHz native;
     * the x2 upsampler stays for a possible
     * revert.
     */
    fun captureRateHz(route: MicRoute): Int = 16_000

    /**
     * AudioRecord buffer size in bytes (0.20.30,
     * record 133). 16 kHz + MIC still starved on
     * 2026-12-26 17:21 (ratio 0.38, bufBytes=6400
     * = 200 ms, minBuf=1280): 100 ms reads returned
     * every ~264 ms on average, so a 200 ms buffer
     * cannot absorb the HAL's delivery gaps and
     * overflow drops are plausible. SCO gets a
     * 1 s buffer; other routes keep 200 ms (proven
     * paths, untouched). The capture thread also
     * runs at urgent-audio priority for SCO.
     */
    fun captureBufferBytes(
        route: MicRoute, rateHz: Int, minBuf: Int
    ): Int = if (route == MicRoute.BT_SCO) {
        maxOf(minBuf, rateHz * 2) // 1 s of PCM16
    } else {
        maxOf(minBuf, rateHz * 2 / 5) // 200 ms
    }

    // AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
    // literal (pure JVM). SCO capture requests this
    // before link-up (0.20.28, record 131): the
    // 16:53 MIC-source turn improved the read ratio
    // to 0.45 and carried real speech, but only the
    // head of the utterance survived, so focus is
    // the next single variable. MODE_IN_COMMUNICATION
    // and setBluetoothScoOn(true) were already set.
    const val SCO_FOCUS_GAIN = 4

    /**
     * SCO downlink silence keepalive (0.20.32,
     * record 135): every capture-side variable
     * (permission, link wait, three sources,
     * 8/16 kHz, focus, buffer, thread priority)
     * left the uplink starved at ratio 0.31-0.51,
     * with the level meter stopping mid-turn
     * (2026-12-26 17:39 / 17:49). The one stream
     * never held open during capture is the
     * downlink: only the 150 ms start beep rides
     * it. Some earphone/HAL pairs gate or pace
     * the uplink when no downlink stream is
     * active, so stream digital silence on the
     * SCO downlink for the whole recording.
     * 8 kHz matches the proven beep path
     * (record 130); 100 ms chunks pace the writer.
     */
    const val SCO_KEEPALIVE_RATE_HZ = 8_000
    const val SCO_KEEPALIVE_CHUNK_SAMPLES = 800

    /**
     * Digital-silence guard (0.20.25, record 128;
     * widened 0.20.26, record 129): a whole turn at
     * peak <= 10/32767 is a dead input path, not
     * quiet speech. The 15:09 SCO turn slipped past
     * at peak 83 / rms 13 (starved noise floor, no
     * speech) and still earned a hallucinated
     * "Thank you.", so near-silence (peak < 200 and
     * rms < 20 over the whole turn) also counts.
     * Real quiet speech exceeds rms 20 easily.
     */
    fun isDigitalSilence(peak: Int, rms: Int = 0): Boolean =
        peak <= 10 || (peak < 200 && rms < 20)
}

/**
 * Streaming x2 linear-interpolation upsampler
 * (0.20.26, record 129): 8 kHz SCO capture to the
 * 16 kHz the memo WAV / LC3 frame paths expect.
 * Keeps the previous sample across chunks so chunk
 * boundaries do not click. Pure JVM for tests.
 */
class Upsampler2x {
    private var prev: Int? = null

    /** Write count*2 samples into out; returns count*2. */
    fun process(
        input: ShortArray, count: Int, out: ShortArray
    ): Int {
        var o = 0
        for (i in 0 until count) {
            val x = input[i].toInt()
            val p = prev ?: x
            out[o++] = ((p + x) / 2).toShort()
            out[o++] = x.toShort()
            prev = x
        }
        return o
    }
}

/**
 * Main-screen chat-name header (0.20.21, stage 2):
 * while idle, optionally show the selected chat's name
 * at the top of the main screen (setting, default OFF,
 * 2026-12-25 decision). Never over recording / bubbles.
 */
object ChatNameHeader {
    fun shouldShow(
        enabled: Boolean, state: AvatarState,
        bubblesShowing: Boolean, pairingConfirm: Boolean
    ): Boolean = enabled && !bubblesShowing &&
        !pairingConfirm && state == AvatarState.IDLE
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
    BT_EARPHONE_SWAP("イヤホンボタン左右", false),
    // Selected-chat name at the main-screen top while
    // idle (0.20.21, stage 2; default OFF).
    CHAT_NAME_HEADER("待機中のチャット名表示", false),
    // Badge alert mode (0.20.21; vibrate/sound made
    // real in 0.20.23, record 126).
    BADGE_ALERT("バッジ通知", false),
    // Silent-mode behaviour (0.20.23, record 126).
    SILENT_MODE("マナーモード時の音", false),
    // BT earphone mic over SCO (0.20.23, record 126).
    BT_EARPHONE_MIC("BTイヤホンマイク", false)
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

    fun chatNameHeader(enabled: Boolean): List<SettingChoiceRow> =
        onOff(
            enabled,
            "待機中、メイン画面の上端に選択中の" +
                "チャット名を表示",
            "表示しない（既定）"
        )

    fun badgeAlert(current: String?): List<SettingChoiceRow> {
        val cur = BadgeAlertMode.normalize(current)
        return BadgeAlertMode.CHOICES.map { mode ->
            SettingChoiceRow(
                BadgeAlertMode.labelJa(mode),
                when (mode) {
                    BadgeAlertMode.LED ->
                        "新着バッジで通知LEDだけ点滅（既定）"
                    BadgeAlertMode.LED_VIBRATE ->
                        "新着バッジでLED点滅＋バイブ"
                    else ->
                        "新着バッジでLED点滅＋音" +
                            "（マナー中はイヤホン接続時のみ音、" +
                            "それ以外はバイブ）"
                },
                mode == cur, mode
            )
        }
    }

    fun silentMode(current: String?): List<SettingChoiceRow> {
        val cur = AudioPolicy.normalizeBehavior(current)
        return AudioPolicy.BEHAVIORS.map { mode ->
            SettingChoiceRow(
                AudioPolicy.behaviorLabelJa(mode),
                when (mode) {
                    AudioPolicy.EARPHONE ->
                        "マナー中でも有線・無線イヤホン" +
                            "接続中は読み上げ・ビープ・" +
                            "バッジ音を鳴らす。未接続なら" +
                            "バイブだけ。アラームは鳴る"
                    AudioPolicy.FOLLOW ->
                        "マナー中は読み上げ・ビープ・" +
                            "バッジ音を止めてバイブだけ。" +
                            "アラームは鳴る"
                    else ->
                        "マナー中でも読み上げ・ビープ・" +
                            "バッジ音を鳴らす"
                },
                mode == cur, mode
            )
        }
    }

    fun btEarphoneMic(enabled: Boolean): List<SettingChoiceRow> =
        onOff(
            enabled,
            "録音時にBTイヤホンのマイクを使う" +
                "（SCO接続、既定）",
            "本体マイクを使う"
        )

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

/**
 * Pager pages: [chats | main | menu] since the 0.20.20
 * reorganization (record 123/124); before that
 * [menu | main | settings]. Settings is now an overlay
 * opened from the menu page.
 */
enum class UiPage { CHATS, MAIN, MENU }

/** One row of the menu page (0.20.20, record 124). */
data class MenuPageRow(
    val kind: Kind,
    val title: String,
    val subtitle: String,
    /** False = greyed placeholder (Note / realtime). */
    val enabled: Boolean
) {
    enum class Kind {
        SETTINGS, NOTE, VOICE_MODE, GEOFENCE, MAP, ALARM
    }
}

/**
 * Menu page rows in display order (0.20.20): settings as
 * one item, Note and the voice-memo/realtime toggle as
 * greyed placeholders until those features land
 * (2026-12-25 owner decision), then the area reminders
 * and alarms that used to sit inside settings. Summaries
 * are passed in so this stays pure.
 */
object MenuPageRows {
    fun build(
        geofenceSummary: String, alarmSummary: String
    ): List<MenuPageRow> = listOf(
        MenuPageRow(
            MenuPageRow.Kind.SETTINGS, "設定",
            "接続・権限・表示・音声など", enabled = true
        ),
        MenuPageRow(
            MenuPageRow.Kind.NOTE, "Note",
            "準備中", enabled = false
        ),
        MenuPageRow(
            MenuPageRow.Kind.VOICE_MODE, "音声モード",
            "ボイスメモ（リアルタイム準備中）", enabled = false
        ),
        MenuPageRow(
            MenuPageRow.Kind.GEOFENCE, "エリアリマインダー",
            geofenceSummary, enabled = true
        ),
        MenuPageRow(
            MenuPageRow.Kind.MAP, "地図",
            "現在地のまわりを見る", enabled = true
        ),
        MenuPageRow(
            MenuPageRow.Kind.ALARM, "アラーム",
            alarmSummary, enabled = true
        )
    )
}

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

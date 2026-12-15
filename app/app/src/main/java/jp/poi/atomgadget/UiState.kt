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
 * See 38-UI-REDESIGN.md.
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
        lastInteractionMs: Long
    ): Boolean {
        val quiet = state == AvatarState.IDLE ||
            state == AvatarState.DARK ||
            state == AvatarState.WORKING
        return quiet && nowMs - lastInteractionMs >= IDLE_AFTER_MS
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

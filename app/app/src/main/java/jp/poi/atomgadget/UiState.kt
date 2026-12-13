package jp.poi.atomgadget

/**
 * UI redesign (0.13.0): pure (Android-free) UI logic so it can be
 * unit-tested on the JVM like AvatarState.kt / HeadsetSpike.kt.
 *
 * - ChatHistory: last ~16 turns, persisted across restart. The
 *   runtime's reply path (WifiSession.onReply) exposes only the
 *   reply text — no user transcript reaches this app — so turns
 *   store reply + timestamp; [ChatTurn.userText] exists so a
 *   future transcript source can fill it without a format change.
 * - ReplyFrameSize: bubble text size / height setting.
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

/** Reply bubble size setting (small / medium / large). */
enum class ReplyFrameSize(
    val prefValue: String,
    val labelJa: String,
    val textSp: Float,
    /** Bubble height cap as a fraction of screen height. */
    val heightFraction: Float
) {
    SMALL("small", "小", 13f, 0.18f),
    MEDIUM("medium", "中", 15f, 0.26f),
    LARGE("large", "大", 18f, 0.38f);

    fun next(): ReplyFrameSize = when (this) {
        SMALL -> MEDIUM
        MEDIUM -> LARGE
        LARGE -> SMALL
    }

    companion object {
        fun fromPref(value: String?): ReplyFrameSize =
            values().firstOrNull { it.prefValue == value } ?: MEDIUM
    }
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

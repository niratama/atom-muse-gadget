package jp.poi.atomgadget

import kotlin.math.abs

/**
 * System (Google) TTS tuning (0.17.1, record 55): voice
 * selection among the engine's Japanese voices, pitch and
 * speech rate. Pure JVM; covered by test-system-tts.sh.
 *
 * The spike trials (VOICEVOX RTF~4, sanoTTS alphabet drops,
 * Marmalade/Kokoro choppy on the P23) left the stock Google
 * TTS as the only realtime option, so tuning it is the
 * practical path. Values are stepped presets picked from
 * a full-screen selection list (0.18.10; originally cycled
 * by tapping the settings rows) — no sliders on a 240px
 * screen.
 */
object SystemTtsPrefs {
    /** Pitch presets (1.0 = engine default). */
    val PITCH_STEPS = listOf(0.7f, 0.85f, 1.0f, 1.15f, 1.3f)

    /** Speech-rate presets (1.0 = engine default). */
    val RATE_STEPS = listOf(0.8f, 0.9f, 1.0f, 1.1f, 1.25f, 1.4f)

    const val DEFAULT_PITCH = 1.0f
    const val DEFAULT_RATE = 1.0f

    /** Snap an arbitrary stored value to the nearest preset. */
    fun normalizePitch(value: Float): Float = snap(value, PITCH_STEPS)
    fun normalizeRate(value: Float): Float = snap(value, RATE_STEPS)

    fun nextPitch(current: Float): Float = next(current, PITCH_STEPS)
    fun nextRate(current: Float): Float = next(current, RATE_STEPS)

    private fun snap(value: Float, steps: List<Float>): Float {
        // !isFinite covers NaN and both infinities
        // (record 83 low): +Infinity used to snap to the
        // minimum step via NaN distances in minByOrNull.
        if (!value.isFinite() || value <= 0f) return 1.0f
        return steps.minByOrNull { abs(it - value) } ?: 1.0f
    }

    private fun next(current: Float, steps: List<Float>): Float {
        val snapped = snap(current, steps)
        val i = steps.indexOf(snapped)
        return steps[(i + 1) % steps.size]
    }

    /** "1.00×" style label for a preset value. */
    fun labelFor(value: Float): String =
        String.format(java.util.Locale.US, "%.2f×", value)

    /**
     * Voice options: engine-default (null) plus the
     * Japanese voice names the engine reported, sorted for
     * a stable order. A stored name the engine no longer
     * offers resolves to default instead of sticking.
     */
    fun voiceOptions(jaVoiceNames: List<String>): List<String?> =
        listOf<String?>(null) + jaVoiceNames.distinct().sorted()

    fun resolveVoice(stored: String?, jaVoiceNames: List<String>): String? =
        if (stored.isNullOrEmpty()) null
        else jaVoiceNames.firstOrNull { it == stored }

    /** How to apply the stored voice choice to an engine. */
    enum class VoiceAction {
        /** setVoice(the stored voice). */
        NAMED,
        /**
         * Re-apply the engine default voice (or the
         * Japanese language when the engine reports no
         * default voice).
         */
        DEFAULT
    }

    /**
     * Record 83 #13-1: choosing 「既定」 (stored null)
     * after a named voice must actively restore the
     * default; merely skipping setVoice left the
     * previous voice installed until service restart.
     * A stored voice the engine no longer offers takes
     * the same default path instead of sticking.
     */
    fun voiceAction(
        stored: String?, jaVoiceNames: List<String>
    ): VoiceAction =
        if (resolveVoice(stored, jaVoiceNames) != null) {
            VoiceAction.NAMED
        } else {
            VoiceAction.DEFAULT
        }

    fun nextVoice(current: String?, jaVoiceNames: List<String>): String? {
        val options = voiceOptions(jaVoiceNames)
        val resolved = resolveVoice(current, jaVoiceNames)
        val i = options.indexOf(resolved)
        return options[(i + 1) % options.size]
    }

    /**
     * Short display label: Google voice names look like
     * "ja-jp-x-jac-lstm-embedded" / "ja-JP-language"; show the
     * distinguishing tail, keep the full name in logs/prefs.
     */
    /**
     * Tracks the Android preferred-engine setting
     * (`tts_default_synth`, issue #1) so a switch can be
     * told apart from a duplicate observer callback.
     * The first observation only establishes the baseline
     * (the engine created afterwards binds whatever is
     * current then); later observations report a change
     * exactly once per distinct value, including a
     * switch back to a previous engine or to unset.
     * Not thread-safe: GadgetRuntime only touches it
     * under ttsLock.
     */
    class DefaultSynthTracker {
        private var seen = false
        private var last: String? = null

        /** True when [current] differs from the last seen. */
        fun observe(current: String?): Boolean {
            if (!seen) {
                seen = true
                last = current
                return false
            }
            if (last == current) return false
            last = current
            return true
        }

        /** Forget the baseline (service stop). */
        fun reset() {
            seen = false
            last = null
        }
    }

    /**
     * How long to wait for TextToSpeech onInit before
     * treating the preferred engine as unreachable
     * (record 110): a force-stopped engine app (observed
     * with chibi-tts, stopped=true) never calls back at
     * all — no SUCCESS, no ERROR — so without a bound
     * the speech queue waits behind a dead init forever.
     * Healthy engines initialize in well under a second
     * on the Atom (chibi load ~0.16 s); 10 s leaves room
     * for a cold Google TTS start.
     */
    const val INIT_TIMEOUT_MS = 10_000L

    /**
     * Fallback engine when the preferred one does not
     * initialize: the first installed TTS engine that is
     * not the preferred package. Null when there is no
     * other engine (the caller then drops the queue and
     * retries the preferred engine on the next reply).
     */
    fun pickFallbackEngine(
        engines: List<String>, preferred: String?
    ): String? = engines.firstOrNull {
        it.isNotEmpty() && it != preferred
    }

    /**
     * Actual bound engine name (record 145).
     * TextToSpeech.getDefaultEngine() reports the
     * Android preferred synth, not necessarily the
     * explicitly bound fallback: after chibi-tts was
     * force-stopped, logs/settings said jp.poi.chibitts
     * while Google voices were bound and speaking.
     * An explicit override wins; otherwise the preferred
     * package requested at creation wins; only when no
     * preferred package is set do we use the platform
     * default report.
     */
    fun boundEngineName(
        engineOverride: String?,
        preferred: String?,
        platformDefault: String?
    ): String? = engineOverride?.takeIf { it.isNotEmpty() }
        ?: preferred?.takeIf { it.isNotEmpty() }
        ?: platformDefault?.takeIf { it.isNotEmpty() }

    /** How often to re-check a fallback for recovery. */
    const val FALLBACK_RECOVERY_CHECK_MS = 30_000L

    /** What to do about a bound fallback engine. */
    enum class FallbackRecovery {
        /** Not on fallback, or no longer applicable. */
        NONE,
        /** Stay on fallback and check again later. */
        WAIT,
        /** Rebind the preferred engine now. */
        REBIND
    }

    /**
     * Fallback recovery decision (record 145). A
     * force-stopped preferred package cannot initialize
     * until its app is explicitly launched, so retrying
     * while stopped only adds a 10 s init timeout.
     * Once the stopped flag clears, rebind at the next
     * idle moment; never interrupt active/waiting speech
     * just to switch voices. Unknown stopped state is
     * treated as retryable when idle (manual reconnect
     * has the same behavior), while a changed preferred
     * package is handled by the synth observer instead.
     */
    fun fallbackRecovery(
        fallbackFor: String?,
        preferred: String?,
        preferredStopped: Boolean?,
        speechIdle: Boolean,
        systemSelected: Boolean
    ): FallbackRecovery = when {
        fallbackFor == null || preferred.isNullOrEmpty() ||
            fallbackFor != preferred || !systemSelected ->
            FallbackRecovery.NONE
        preferredStopped == true || !speechIdle ->
            FallbackRecovery.WAIT
        else -> FallbackRecovery.REBIND
    }

    /**
     * Utterance watchdog budget (record 114): how long to
     * wait for onDone before treating the engine as stuck
     * and advancing the speech queue.
     *
     * The old estimate (~7 chars/s + 10 s, capped at 90 s)
     * fired during normal long replies on chibi-tts: the
     * spoken text is capped at 500 chars, which at a
     * realistic Japanese pace of ~5 chars/s (pauses and
     * number/symbol expansion included) already needs
     * ~100 s, and more at a reduced speech rate. The
     * watchdog then stopped the engine mid-sentence.
     *
     * Budget at a conservative 4 chars/s at rate 1.0
     * (250 ms/char, scaled by the speech-rate setting)
     * plus a 20 s start/synthesis buffer, at least 30 s,
     * at most 300 s so a genuinely stuck engine still
     * frees the queue within five minutes. The longest
     * spoken reply (~506 chars at the slowest 0.8x rate)
     * budgets ~178 s, inside the cap.
     */
    fun utteranceWatchdogMs(textLength: Int, rate: Float): Long {
        val len = textLength.coerceAtLeast(0)
        val scaled = (len * 250.0 / normalizeRate(rate)).toLong()
        return (scaled + 20_000L).coerceIn(30_000L, 300_000L)
    }

    /**
     * Japanese voice names out of an engine's voice list
     * (name to locale-language pairs, so this stays pure
     * JVM): Japanese only, distinct, stable sorted order.
     */
    fun jaVoiceNames(
        voices: List<Pair<String, String?>>
    ): List<String> = voices
        .filter { it.second == "ja" }
        .map { it.first }
        .distinct().sorted()

    /** Outcome of a manual voice-list refresh (record 121). */
    data class VoiceRefreshOutcome(
        /** List to keep (fetched on success, previous on failure). */
        val names: List<String>,
        /** Whether [names] is known (vs not fetched yet). */
        val known: Boolean,
        val success: Boolean
    )

    /**
     * Manual voice-list refresh (record 121): a fetched
     * list (possibly empty — the engine really reports no
     * Japanese voices) replaces the cache; a failed fetch
     * (null) keeps the previous list and its known flag,
     * so the settings voice list never regresses to
     * "loading" or loses voices on a transient error.
     */
    fun voiceRefreshOutcome(
        fetched: List<String>?,
        previous: List<String>,
        previousKnown: Boolean
    ): VoiceRefreshOutcome = if (fetched != null) {
        VoiceRefreshOutcome(fetched, known = true, success = true)
    } else {
        VoiceRefreshOutcome(previous, previousKnown, success = false)
    }

    /**
     * Settings summary for the manual TTS maintenance row
     * (record 121): bound engine + Japanese voice count,
     * or the not-yet-known states. [engineName] is the
     * bound engine package (null when none bound),
     * [ready] its init state.
     */
    fun maintenanceSummary(
        engineName: String?,
        ready: Boolean,
        jaVoiceCount: Int,
        voicesKnown: Boolean,
        fallbackFor: String? = null,
        preferredStopped: Boolean? = null
    ): String = when {
        engineName == null && !ready -> "未接続"
        !ready -> "接続中…"
        fallbackFor != null && preferredStopped == true ->
            "$engineName（代替）・声${jaVoiceCount}件・" +
                "優先エンジン停止中"
        fallbackFor != null ->
            "$engineName（代替）・声${jaVoiceCount}件"
        voicesKnown -> "$engineName・声${jaVoiceCount}件"
        else -> "$engineName・声未取得"
    }

    /** Manual reconnect result (record 121), for Toast/log. */
    fun reconnectMessage(
        engineName: String?,
        jaVoiceCount: Int,
        fallback: Boolean,
        preferredStopped: Boolean? = null
    ): String = if (fallback) {
        "優先エンジンが応答しないため" +
            "${engineName ?: "別エンジン"}（代替）で" +
            "再接続しました（声${jaVoiceCount}件）" +
            if (preferredStopped == true) {
                "。優先エンジンのアプリを一度開くと" +
                    "自動で戻ります"
            } else {
                ""
            }
    } else {
        "TTSエンジンを再接続しました" +
            "（${engineName ?: "不明"}・声${jaVoiceCount}件）"
    }

    /** Manual reconnect failure (record 121), for Toast/log. */
    fun reconnectFailureMessage(): String =
        "TTSエンジンに接続できませんでした。" +
            "次の返信で再試行します"

    /** Manual voice-list refresh result (record 121). */
    fun voiceRefreshMessage(
        outcome: VoiceRefreshOutcome,
        engineName: String?,
        fallback: Boolean = false,
        preferredStopped: Boolean? = null
    ): String = if (outcome.success) {
        "音声リストを再取得しました" +
            "（${engineName ?: "不明"}" +
            (if (fallback) "（代替）" else "") +
            "・声${outcome.names.size}件）" +
            if (fallback && preferredStopped == true) {
                "。優先エンジンのアプリを一度開くと" +
                    "自動で戻ります"
            } else {
                ""
            }
    } else if (outcome.known) {
        "音声リストを取得できませんでした。" +
            "既存の一覧（声${outcome.names.size}件）を保持します"
    } else {
        "音声リストを取得できませんでした"
    }

    fun voiceLabel(name: String?): String {
        if (name.isNullOrEmpty()) return "既定"
        val tail = name
            .removePrefix("ja-jp-x-")
            .removePrefix("ja-JP-")
            .removePrefix("ja-jp-")
        return if (tail.length <= 18) tail else tail.take(18) + "…"
    }
}

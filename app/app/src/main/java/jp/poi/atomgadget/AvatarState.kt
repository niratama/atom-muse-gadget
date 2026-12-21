package jp.poi.atomgadget

import kotlin.math.PI
import kotlin.math.sin

/**
 * Goma avatar display (0.12.0, video 0.14.0): pure state
 * resolution.
 *
 * Since 0.14.0 the main screen plays a muted looping
 * 240x240 H.264 video per state (assets/avatar/ mp4 files,
 * 042-AVATAR-ANIM-MATERIALS.md) over a black panel; the
 * per-state PNG ([asset]) stays underneath as the poster
 * shown until the first video frame renders and as the
 * fallback if playback fails. The screensaver is a still
 * (canonical image on black), no video.
 *   idle        -> avatar/idle.mp4        (6 fps, tail sway)
 *   recording   -> avatar/recording.mp4   (face close-up,
 *                                          listening)
 *   waiting     -> avatar/thinking.mp4    (PC work)
 *   speaking    -> avatar/speaking.mp4    (face close-up,
 *                                          talking)
 *   dark        -> avatar/disconnected.mp4(6 fps, curled up
 *                                          sleeping)
 *   waking      -> avatar/waking.mp4      (full-body stretch)
 *   working     -> avatar/connecting.mp4  (making-something)
 *   pairing     -> avatar/pairing.mp4     (loaf pose)
 *   touch       -> avatar/touch.mp4       (petted, happy;
 *                                          idle tap, 0.14.3)
 *   screensaver -> avatar/screensaver.png (still)
 *
 * Priority: recording > speaking > waiting > waking > working >
 * idle/dark, so a new PTT press during TTS immediately shows the
 * recording face, and the dark face only appears when nothing
 * else is going on.
 */
enum class AvatarState(val asset: String, val videoAsset: String?) {
    IDLE("goma_idle.png", "avatar/idle.mp4"),
    RECORDING("goma_waking.png", "avatar/recording.mp4"),
    WAITING("goma_working.png", "avatar/thinking.mp4"),
    SPEAKING("goma_making.png", "avatar/speaking.mp4"),
    DARK("goma_dark.png", "avatar/disconnected.mp4"),
    WAKING("goma_waking.png", "avatar/waking.mp4"),
    WORKING("goma_working.png", "avatar/connecting.mp4"),
    PAIRING("goma_milestone.png", "avatar/pairing.mp4"),
    TOUCH("goma_idle.png", "avatar/touch.mp4"),
    // Upside-down spike (0.18.19, record 81): one-shot
    // clip with rotate=180 metadata; debug trigger only.
    UPSIDE_DOWN("goma_idle.png", "avatar/upside-down.mp4"),
    SCREENSAVER("avatar/screensaver.png", null);

    val label: String get() = name.lowercase()

    /** One-shot states play once (upside-down spike). */
    val loops: Boolean get() = this != UPSIDE_DOWN

    /**
     * State label under the avatar (0.13.0), hidden while idle:
     * null means "show nothing".
     */
    val labelJa: String? get() = when (this) {
        IDLE, SCREENSAVER, TOUCH, UPSIDE_DOWN -> null
        RECORDING -> "録音中"
        WAITING -> "考え中"
        SPEAKING -> "読み上げ中"
        DARK -> "未接続"
        WAKING -> "おはよう"
        WORKING -> "接続中…"
        PAIRING -> "ペアリング待ち"
    }
}

/**
 * Server activity label (record 93): agent.status
 * activity_code/text shown as-is under the avatar,
 * without changing the face (owner choice). Known
 * codes get a Japanese label; the server's
 * activity_text (owner's language) wins when present.
 * idle/online show no label at all (owner choice,
 * record 94: 待機中はラベル不要). Unknown busy codes
 * fall back to 作業中.
 */
object ActivityLabel {
    fun labelFor(code: String?, text: String?): String? {
        val c = code?.trim()?.lowercase().orEmpty()
        if (c.isEmpty()) return null
        if (c == "online" || c == "idle") return null
        val server = text?.replace(Regex("[\\s\\p{Cc}]+"), " ")
            ?.trim()?.take(40)?.trim()
        if (!server.isNullOrEmpty()) return server
        return when (c) {
            "working" -> "作業中"
            "responding" -> "返信中"
            "making_something" -> "作成中"
            "waiting_for_subagents" -> "サブエージェント待ち"
            "needs_approval" -> "承認待ち"
            "out_of_credits" -> "クレジット不足"
            "thinking" -> "考え中"
            "researching" -> "調査中"
            else -> "作業中"
        }
    }
}

/**
 * Avatar zoom while recording (0.12.2, reframed 0.12.3).
 * Legacy since 0.14.0: the recording video is already a face
 * close-up, so MainActivity no longer applies zoom/bob/nod
 * transforms (double motion); kept as tested pure math in
 * case a still-image mode returns. The recording framing
 * was upper-body — scale 1.5 with the pivot in
 * the upper area so the head/shoulders fill the frame (listening
 * feel, per user direction), while idle stays full-body at 1.0.
 * Pure scale math; MainActivity animates scaleX/Y (no layout
 * change). Level pulse adds up to +0.05 on top of the recording
 * zoom, driven by the existing meter fraction.
 */
object AvatarZoom {
    const val NORMAL_SCALE = 1.0f
    const val RECORDING_SCALE = 1.5f
    const val LEVEL_PULSE_MAX = 0.05f
    const val ZOOM_DURATION_MS = 250L
    const val PULSE_DURATION_MS = 120L

    /** Pivot height as a fraction of view height: upper area
     *  while recording (head stays put, body crops below),
     *  center otherwise. */
    const val RECORDING_PIVOT_Y_FRACTION = 0.32f
    const val NORMAL_PIVOT_Y_FRACTION = 0.5f

    fun targetScale(state: AvatarState): Float =
        if (state == AvatarState.RECORDING) RECORDING_SCALE else NORMAL_SCALE

    fun pivotYFraction(state: AvatarState): Float =
        if (state == AvatarState.RECORDING) RECORDING_PIVOT_Y_FRACTION
        else NORMAL_PIVOT_Y_FRACTION

    fun scaleForLevel(fraction: Float): Float =
        RECORDING_SCALE + LEVEL_PULSE_MAX * fraction.coerceIn(0f, 1f)
}

/**
 * Avatar motion split (0.12.3), pure math. User direction:
 * recording = upper-body listening; idle = full-body casual
 * animation.
 *
 * - IDLE: slow bob (translationY sine, 2.6 s) + slight tilt
 *   sway (3.4 s), plus an occasional brief swap to a pool
 *   variant image (base) every 20-40 s
 *   for ~3.5 s — casual life, not a slideshow.
 * - RECORDING: no bob; tilt/nod driven by mic level (quiet =
 *   slight lean one way, loud = nod the other), on top of the
 *   upper-body zoom + level pulse in AvatarZoom.
 * - WAITING/SPEAKING: mild bob only.
 * - DARK: static (all offsets zero).
 *
 * Legacy since 0.14.0 (see AvatarZoom): the ticker now only
 * drives waking expiry and the screensaver.
 */
object AvatarMotion {
    const val TICK_MS = 50L

    const val IDLE_BOB_PERIOD_MS = 2600.0
    const val IDLE_BOB_AMPLITUDE_DP = 4f
    const val IDLE_TILT_PERIOD_MS = 3400.0
    const val IDLE_TILT_AMPLITUDE_DEG = 1.2f

    const val MILD_BOB_PERIOD_MS = 2200.0
    const val MILD_BOB_AMPLITUDE_DP = 2f

    /** Recording nod: rotation at silence / at full level. */
    const val NOD_QUIET_DEG = -1.5f
    const val NOD_LOUD_DEG = 2.5f

    /** Idle variant swap cadence. */
    const val SWAP_MIN_DELAY_MS = 20_000L
    const val SWAP_MAX_DELAY_MS = 40_000L
    const val SWAP_DURATION_MS = 3_500L
    // 0.13.9: working/making/milestone became state faces, so
    // the casual idle swap uses base only (a state face popping
    // up while idle would read as a state change).
    val IDLE_VARIANT_ASSETS = listOf("goma_base.png")

    private fun sine(tMs: Long, periodMs: Double): Float =
        sin(2.0 * PI * (tMs % periodMs.toLong()) / periodMs).toFloat()

    /** Vertical bob offset in dp (multiply by density). */
    fun bobDp(state: AvatarState, tMs: Long): Float = when (state) {
        AvatarState.IDLE ->
            IDLE_BOB_AMPLITUDE_DP * sine(tMs, IDLE_BOB_PERIOD_MS)
        AvatarState.WAITING, AvatarState.SPEAKING,
        AvatarState.WAKING, AvatarState.WORKING,
        AvatarState.PAIRING, AvatarState.TOUCH,
        AvatarState.UPSIDE_DOWN ->
            MILD_BOB_AMPLITUDE_DP * sine(tMs, MILD_BOB_PERIOD_MS)
        AvatarState.RECORDING, AvatarState.DARK,
        AvatarState.SCREENSAVER -> 0f
    }

    /** Idle sway rotation in degrees (recording uses nod). */
    fun swayDeg(state: AvatarState, tMs: Long): Float = when (state) {
        AvatarState.IDLE ->
            IDLE_TILT_AMPLITUDE_DEG * sine(tMs, IDLE_TILT_PERIOD_MS)
        else -> 0f
    }

    /** Recording listening nod from mic level fraction 0..1. */
    fun nodDeg(levelFraction: Float): Float {
        val f = levelFraction.coerceIn(0f, 1f)
        return NOD_QUIET_DEG + (NOD_LOUD_DEG - NOD_QUIET_DEG) * f
    }

    /** Delay until the next idle variant swap, from a uniform
     *  random in [0,1). Always within [20 s, 40 s]. */
    fun swapDelayMs(random01: Float): Long {
        val f = random01.coerceIn(0f, 0.999999f)
        return SWAP_MIN_DELAY_MS +
            ((SWAP_MAX_DELAY_MS - SWAP_MIN_DELAY_MS) * f).toLong()
    }

    /** Pick a variant index from a uniform random in [0,1),
     *  never repeating [previous] (pass -1 for none). */
    fun variantIndex(random01: Float, previous: Int): Int {
        val n = IDLE_VARIANT_ASSETS.size
        var idx = (random01.coerceIn(0f, 0.999999f) * n).toInt()
        if (idx == previous) idx = (idx + 1) % n
        return idx
    }
}

object AvatarResolver {
    fun resolve(
        wifiUp: Boolean,
        recording: Boolean,
        waiting: Boolean,
        speaking: Boolean,
        waking: Boolean = false,
        wifiConnecting: Boolean = false
    ): AvatarState = when {
        recording -> AvatarState.RECORDING
        speaking -> AvatarState.SPEAKING
        waiting -> AvatarState.WAITING
        waking -> AvatarState.WAKING
        wifiConnecting -> AvatarState.WORKING
        wifiUp -> AvatarState.IDLE
        else -> AvatarState.DARK
    }
}

/**
 * Touch reaction (0.14.3): tapping the avatar while idle
 * plays the petted/happy clip once (4 s) and returns to
 * idle. Only from IDLE — a tap never interrupts recording,
 * waiting, speaking, pairing, or the disconnected face.
 * Retapping during the reaction extends it.
 */
object TouchPolicy {
    const val TOUCH_DURATION_MS = 4_000L

    fun canTouch(shownState: AvatarState): Boolean =
        shownState == AvatarState.IDLE ||
            shownState == AvatarState.TOUCH

    fun effectiveState(
        runtimeState: AvatarState,
        nowMs: Long,
        touchUntilMs: Long
    ): AvatarState =
        if (nowMs < touchUntilMs &&
            runtimeState == AvatarState.IDLE
        ) {
            AvatarState.TOUCH
        } else {
            runtimeState
        }
}

/**
 * Avatar video double-buffer race guard (0.20.14,
 * record 117). A state can flip back to the clip that
 * is already showing while the next clip is still
 * preparing (remote-shutter short press: recording ->
 * idle in ~140 ms, before recording.mp4 finished
 * preparing). The prepare must then be cancelled, or
 * its late "showing" swap wins over the current state
 * and the recording face stays up while idle. Pure
 * decisions; MainActivity owns the players.
 */
object AvatarVideoPolicy {
    /** A pending prepare no longer matches the desired
     *  clip and must be cancelled (generation bump +
     *  release) before it can swap in. */
    fun shouldCancelPending(
        desiredAsset: String?,
        pendingAsset: String?
    ): Boolean =
        pendingAsset != null && pendingAsset != desiredAsset

    /** A prepared/swap callback is stale when the desired
     *  clip moved on while it was preparing. */
    fun isStalePrepare(
        asset: String,
        desiredAsset: String?
    ): Boolean = asset != desiredAsset

    /** The pending slot may become visible only while it
     *  is still the desired clip of the current
     *  generation. */
    fun canSwap(
        generation: Int,
        currentGeneration: Int,
        slot: Int,
        pendingSlot: Int,
        prepared: Boolean,
        pendingAsset: String?,
        desiredAsset: String?
    ): Boolean =
        generation == currentGeneration &&
            pendingSlot == slot && prepared &&
            pendingAsset != null &&
            pendingAsset == desiredAsset
}

/**
 * Upside-down演出判定 (0.18.21, record 82, plan 80).
 * Pure JVM: OrientationEventListener degrees in, fire /
 * rotate-target decisions out. Physical portrait (0 deg)
 * vs reverse portrait (180 deg), each ±30 deg; sideways
 * and flat (-1) are ignored. Fires only after the
 * opposite orientation holds for [HOLD_MS]; the caller
 * gates on auto-rotation ON + IDLE + main screen, and
 * re-evaluates on a ticker because the listener only
 * reports changes (a held-still device sends nothing).
 */
class UpsideDownPolicy {
    private var candidateSinceMs = -1L
    private var cooldownUntilMs = 0L
    var playing = false
        private set

    /** true = physical reverse portrait, false = physical
     *  portrait, null = sideways / flat / unknown. */
    fun classify(degrees: Int): Boolean? = when {
        degrees < 0 -> null
        degrees in 150..210 -> true
        degrees <= 30 || degrees >= 330 -> false
        else -> null
    }

    /** Returns true exactly once when the演出 should fire. */
    fun onOrientation(
        degrees: Int,
        nowMs: Long,
        currentReverse: Boolean,
        canFire: Boolean
    ): Boolean {
        if (playing || !canFire || nowMs < cooldownUntilMs) {
            candidateSinceMs = -1L
            return false
        }
        val target = classify(degrees)
        if (target == null || target == currentReverse) {
            candidateSinceMs = -1L
            return false
        }
        if (candidateSinceMs < 0L) {
            candidateSinceMs = nowMs
            return false
        }
        if (nowMs - candidateSinceMs < HOLD_MS) return false
        candidateSinceMs = -1L
        playing = true
        return true
    }

    /** Playback finished: rotate to the physical orientation
     *  at finish time (returned-to-normal or sideways/flat
     *  keeps the current screen orientation). */
    fun finish(
        degrees: Int,
        nowMs: Long,
        currentReverse: Boolean
    ): Boolean {
        playing = false
        candidateSinceMs = -1L
        cooldownUntilMs = nowMs + COOLDOWN_MS
        return classify(degrees) ?: currentReverse
    }

    fun cancel(nowMs: Long) {
        playing = false
        candidateSinceMs = -1L
        cooldownUntilMs = nowMs + COOLDOWN_MS
    }

    fun resetCandidate() {
        candidateSinceMs = -1L
    }

    companion object {
        const val HOLD_MS = 600L
        const val COOLDOWN_MS = 1_000L
    }
}

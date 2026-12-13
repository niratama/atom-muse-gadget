package jp.poi.atomgadget

/**
 * Headset button (spikes 0.10.2-0.10.4, production 0.11.0).
 *
 * Question was: does a wired headset button's ACTION_DOWN /
 * ACTION_UP reach this app on the Atom (Android 9), so it could
 * replace the side PTT key when earphones are in use? Answer:
 * MediaSession routing is dead on this device (PAUSED and
 * PLAYING+focus both got zero events), but an AccessibilityService
 * key filter captures clean DOWN/UP pairs screen-on. Screen-off
 * delivered nothing (CPU asleep), so 0.11.0 holds a wake lock
 * while a wired headset is plugged in and wires the center
 * button into the same path as the PTT broadcast.
 *
 * 0.11.4: the accessibility setting turns OFF on app update,
 * so plugging a headset in while it is disabled shows a
 * prominent prompt (main screen + one notification per plug).
 *
 * 0.11.2: holding the center button mutes the headset mic
 * (measured: silentChunks=98% while held, side PTT normal),
 * so hold-to-talk cannot work on this button. It is now a
 * toggle: click starts the turn, next click ends+sends
 * (HeadsetToggleMachine). The side PTT key stays hold-to-talk.
 *
 * This file is the pure (Android-free) half: keycode naming,
 * press tracking/formatting, plug/wake-lock policy and the
 * PTT gate decision, so it can be unit-tested on the JVM like
 * Resilience.kt. The plumbing lives in GadgetRuntime;
 * HeadsetKeyService is the AccessibilityService and
 * HeadsetButtonReceiver the (dead-route) manifest receiver.
 * See 35-HEADSET-SPIKE.md and 36-HEADSET-PTT.md.
 */
object HeadsetKeys {
    // KeyEvent codes of interest (android.view.KeyEvent values,
    // duplicated as literals to stay Android-free for JVM tests).
    const val KEYCODE_HEADSETHOOK = 79
    const val KEYCODE_MEDIA_PLAY_PAUSE = 85
    const val KEYCODE_MEDIA_STOP = 86
    const val KEYCODE_MEDIA_NEXT = 87
    const val KEYCODE_MEDIA_PREVIOUS = 88
    const val KEYCODE_MEDIA_PLAY = 126
    const val KEYCODE_MEDIA_PAUSE = 127
    const val KEYCODE_VOLUME_UP = 24
    const val KEYCODE_VOLUME_DOWN = 25
    const val KEYCODE_VOICE_ASSIST = 231

    const val ACTION_DOWN = 0
    const val ACTION_UP = 1

    fun name(keyCode: Int): String = when (keyCode) {
        KEYCODE_HEADSETHOOK -> "HEADSETHOOK"
        KEYCODE_MEDIA_PLAY_PAUSE -> "MEDIA_PLAY_PAUSE"
        KEYCODE_MEDIA_STOP -> "MEDIA_STOP"
        KEYCODE_MEDIA_NEXT -> "MEDIA_NEXT"
        KEYCODE_MEDIA_PREVIOUS -> "MEDIA_PREVIOUS"
        KEYCODE_MEDIA_PLAY -> "MEDIA_PLAY"
        KEYCODE_MEDIA_PAUSE -> "MEDIA_PAUSE"
        KEYCODE_VOLUME_UP -> "VOLUME_UP"
        KEYCODE_VOLUME_DOWN -> "VOLUME_DOWN"
        KEYCODE_VOICE_ASSIST -> "VOICE_ASSIST"
        else -> "KEY_$keyCode"
    }

    /**
     * Spike 3: only the center button is intercepted by the
     * AccessibilityService. Volume keys must pass through so
     * volume control keeps working.
     */
    fun isCenterButton(keyCode: Int): Boolean =
        keyCode == KEYCODE_HEADSETHOOK ||
            keyCode == KEYCODE_MEDIA_PLAY_PAUSE

    fun actionName(action: Int): String = when (action) {
        ACTION_DOWN -> "DOWN"
        ACTION_UP -> "UP"
        else -> "ACTION_$action"
    }
}

/**
 * Tracks press state per keycode so an UP can report how long the
 * button was held, and a DOWN repeat (long-press auto-repeat, if
 * the stack sends it) is distinguishable from a fresh press.
 * Thread-safe: media-button callbacks and the manifest receiver
 * may land on different threads.
 */
class HeadsetPressTracker {
    private val downAtMs = HashMap<Int, Long>()

    /**
     * Record one key event; returns the log line body (without the
     * "headset:" prefix). [eventTimeMs] is KeyEvent.eventTime
     * (uptimeMillis clock); deltas are computed on that clock.
     */
    @Synchronized
    fun onEvent(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        eventTimeMs: Long,
        source: String
    ): String {
        val base = "${HeadsetKeys.name(keyCode)} " +
            "${HeadsetKeys.actionName(action)} repeat=$repeatCount via=$source"
        return when (action) {
            HeadsetKeys.ACTION_DOWN -> {
                val prev = downAtMs[keyCode]
                if (prev == null) {
                    downAtMs[keyCode] = eventTimeMs
                    "$base (press start)"
                } else {
                    "$base held=${eventTimeMs - prev}ms"
                }
            }
            HeadsetKeys.ACTION_UP -> {
                val prev = downAtMs.remove(keyCode)
                if (prev == null) {
                    // The DOWN never reached us (consumed elsewhere,
                    // or the stack only delivers the click as UP).
                    "$base held=? (no DOWN seen)"
                } else {
                    "$base held=${eventTimeMs - prev}ms"
                }
            }
            else -> base
        }
    }

    /** True while any tracked key is between DOWN and UP. */
    @Synchronized
    fun isPressed(keyCode: Int): Boolean = downAtMs.containsKey(keyCode)

    /**
     * Drop a key's press state without an UP (0.11.0): the two
     * center-button keycodes are one logical button, so an UP
     * under the other code must not leave a stale DOWN behind.
     */
    @Synchronized
    fun forget(keyCode: Int) {
        downAtMs.remove(keyCode)
    }
}

/**
 * Production PTT gate (0.11.0): which headset key events act as
 * PTT down/up. Only AccessibilityService events count — the
 * MediaSession/receiver routes are dead on this device, and if
 * they ever did deliver, acting on them too would double-fire
 * turns. Repeat DOWNs and orphan UPs never act; a second DOWN
 * while already pressed (either center keycode) is not a new
 * press. [alreadyPressed] is the tracker's state before this
 * event, across both center keycodes.
 */
object HeadsetPttGate {
    enum class Action { NONE, DOWN, UP }

    fun decide(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        source: String,
        alreadyPressed: Boolean
    ): Action {
        if (source != "accessibility") return Action.NONE
        if (!HeadsetKeys.isCenterButton(keyCode)) return Action.NONE
        return when (action) {
            HeadsetKeys.ACTION_DOWN ->
                if (repeatCount > 0 || alreadyPressed) Action.NONE
                else Action.DOWN
            HeadsetKeys.ACTION_UP ->
                if (alreadyPressed) Action.UP else Action.NONE
            else -> Action.NONE
        }
    }
}

/**
 * Toggle-recording state machine (0.11.2). The center button
 * cannot be hold-to-talk: while held, the headset mic line is
 * shorted/muted (measured silentChunks=98%, peak spikes only;
 * side PTT peak=16570, silent 1%). So a click (a completed
 * DOWN+UP, decided on UP when the mic is unmuted again)
 * toggles: first click starts the turn, second ends+sends.
 * Both transitions fire on UP for symmetry — start must wait
 * for release anyway, and ending on UP keeps the click's own
 * mute/click noise out of the tail the same way.
 *
 * Precedence on a click:
 * - Pairing confirmation waiting: the click confirms and does
 *   NOT toggle (a turn must not start under the prompt, and a
 *   toggle recording already running keeps running).
 * - Toggle recording running: stop+send.
 * - Side-PTT hold turn running: ignore — the PTT key owns
 *   that turn and its release ends it; a headset click must
 *   not end or restart it.
 * - Otherwise: start.
 *
 * [onExternalEnd] covers ends that are not a click: 60 s cap,
 * headset unplug, side-PTT press during toggle recording.
 * All end+send (the speech so far is worth keeping), and it
 * is idempotent so racing end paths cannot double-send.
 *
 * Not thread-safe by design: the runtime only touches it on
 * its single worker thread, serialized with turn start/stop.
 */
class HeadsetToggleMachine {
    enum class ClickAction { CONFIRM, START, STOP, IGNORE_PTT_ACTIVE }
    enum class EndAction { STOP_SEND, NONE }

    var recording: Boolean = false
        private set

    fun onClick(
        pairingAwaiting: Boolean,
        pttTurnActive: Boolean
    ): ClickAction {
        if (pairingAwaiting) return ClickAction.CONFIRM
        if (recording) {
            recording = false
            return ClickAction.STOP
        }
        if (pttTurnActive) return ClickAction.IGNORE_PTT_ACTIVE
        recording = true
        return ClickAction.START
    }

    /**
     * The START click was dispatched but the turn did not
     * actually start (no connection, capture failed, not set
     * up): roll back so the next click retries START instead
     * of "stopping" a recording that never existed.
     */
    fun onStartFailed() {
        recording = false
    }

    /** Cap / unplug / side-PTT end. Idempotent. */
    fun onExternalEnd(): EndAction {
        if (!recording) return EndAction.NONE
        recording = false
        return EndAction.STOP_SEND
    }
}

/**
 * Wired-headset plug detection helpers (0.11.0). AudioDeviceInfo
 * type values duplicated as literals to stay Android-free.
 */
object HeadsetPlug {
    const val TYPE_WIRED_HEADSET = 3    // with microphone
    const val TYPE_WIRED_HEADPHONES = 4 // no microphone

    fun isWiredType(type: Int): Boolean =
        type == TYPE_WIRED_HEADSET || type == TYPE_WIRED_HEADPHONES

    /** ACTION_HEADSET_PLUG "state" extra: 1 = plugged. */
    fun pluggedFromPlugState(state: Int): Boolean = state == 1

    /** ACTION_HEADSET_PLUG "microphone" extra: 1 = mic present. */
    fun micFromPlugExtra(microphone: Int): Boolean = microphone == 1
}

/**
 * Wake-lock policy (0.11.0): screen-off, the CPU sleeps and
 * AccessibilityService key events are never delivered (spike 3:
 * 5 presses, zero events). Holding PARTIAL_WAKE_LOCK keeps the
 * CPU schedulable so DOWN/UP arrive. Only worth the battery
 * while a headset is actually plugged in AND the button can be
 * captured (accessibility service enabled); otherwise the lock
 * would burn power for a button nobody can press / we cannot
 * hear.
 */
object HeadsetWakePolicy {
    fun shouldHold(plugged: Boolean, accessibilityEnabled: Boolean): Boolean =
        plugged && accessibilityEnabled
}

/**
 * Spike 2 (0.10.3) claim helpers. Spike 1 showed a STATE_PAUSED
 * session receives nothing: buttons went to the foreground window
 * and long-press to the system assist UI. Spike 2 therefore claims
 * STATE_PLAYING and requests audio focus, with a UI toggle back to
 * PAUSED for A/B. Pure naming helpers live here for JVM tests.
 */
object HeadsetClaim {
    // AudioManager focus-change values (literals, Android-free).
    const val FOCUS_GAIN = 1
    const val FOCUS_GAIN_TRANSIENT = 2
    const val FOCUS_GAIN_TRANSIENT_MAY_DUCK = 3
    const val FOCUS_GAIN_TRANSIENT_EXCLUSIVE = 4
    const val FOCUS_LOSS = -1
    const val FOCUS_LOSS_TRANSIENT = -2
    const val FOCUS_LOSS_TRANSIENT_CAN_DUCK = -3

    fun focusChangeName(change: Int): String = when (change) {
        FOCUS_GAIN -> "GAIN"
        FOCUS_GAIN_TRANSIENT -> "GAIN_TRANSIENT"
        FOCUS_GAIN_TRANSIENT_MAY_DUCK -> "GAIN_TRANSIENT_MAY_DUCK"
        FOCUS_GAIN_TRANSIENT_EXCLUSIVE -> "GAIN_TRANSIENT_EXCLUSIVE"
        FOCUS_LOSS -> "LOSS"
        FOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
        FOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
        else -> "FOCUS_$change"
    }

    fun claimLabel(playing: Boolean): String =
        if (playing) "PLAYING+focus" else "PAUSED"
}

/**
 * Bridge between the manifest receiver (which the system may start
 * in a fresh process, or deliver to while our session is not the
 * routed one) and the runtime. The runtime installs [listener]
 * while it runs; the receiver always logs to logcat itself, and
 * forwards here when a runtime exists.
 */
object HeadsetSpikeState {
    @Volatile
    var listener: ((
        keyCode: Int, action: Int, repeatCount: Int,
        eventTimeMs: Long, source: String
    ) -> Unit)? = null

    /** Spike 3: true while HeadsetKeyService is bound. */
    @Volatile
    var accessibilityConnected: Boolean = false

    /**
     * 0.11.0: runtime hook fired when the AccessibilityService
     * binds/unbinds, so the headset wake lock can follow the
     * enabled state without polling.
     */
    @Volatile
    var onAccessibilityChanged: (() -> Unit)? = null
}

/**
 * Spike 3: is our AccessibilityService enabled? The system
 * stores enabled services in Settings.Secure
 * ENABLED_ACCESSIBILITY_SERVICES as a colon-separated list of
 * flattened component names, in either short form
 * (pkg/.Class) or long form (pkg/pkg.Class). Pure parsing so
 * it is JVM-testable; the Activity supplies the raw string.
 */
object AccessibilityState {
    fun isEnabled(
        enabledServices: String?,
        packageName: String,
        className: String
    ): Boolean {
        if (enabledServices.isNullOrEmpty()) return false
        val short = "$packageName/$className"
        val long = "$packageName/$packageName$className"
        return enabledServices.split(':').any {
            it == short || it == long
        }
    }
}

/**
 * Accessibility-off prompt policy (0.11.4). The accessibility
 * setting turns OFF on app update (measured), and without it
 * the headset button is dead — but the only sign was a line in
 * the detail view. Prompt only while a headset is actually
 * plugged in: no headset, no nagging.
 */
object AccessibilityPromptPolicy {
    fun shouldShow(plugged: Boolean, accessibilityEnabled: Boolean): Boolean =
        plugged && !accessibilityEnabled
}

/**
 * Once-per-plug notification edge detector (0.11.4): fire when
 * the prompt condition first becomes true for a plug session,
 * never again until the headset is unplugged (replug re-arms).
 * Plugging in with accessibility on, then turning it off while
 * still plugged, still fires once. Repeated state refreshes
 * (Activity resume, sticky re-delivery) do not refire.
 */
class AccessibilityPromptNotifier {
    private var armed = true

    @Synchronized
    fun onState(plugged: Boolean, accessibilityEnabled: Boolean): Boolean {
        if (!plugged) {
            armed = true
            return false
        }
        if (accessibilityEnabled || !armed) return false
        armed = false
        return true
    }
}

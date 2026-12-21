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
 * HeadsetKeyService is the AccessibilityService.
 *
 * 0.13.0: the dead MediaSession claim route (session, audio
 * focus, manifest receiver, UI toggle) was removed entirely.
 * The PTT gate still ignores every non-accessibility source,
 * so if some other route ever delivers an event it cannot
 * double-fire a turn. See 035-HEADSET-SPIKE.md,
 * 036-HEADSET-PTT.md and 038-UI-REDESIGN.md.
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
    // BT remote-shutter diagnostic candidates (0.20.12, record 115).
    const val KEYCODE_DPAD_CENTER = 23
    const val KEYCODE_CAMERA = 27
    const val KEYCODE_ENTER = 66
    const val KEYCODE_NUMPAD_ENTER = 160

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
        KEYCODE_DPAD_CENTER -> "DPAD_CENTER"
        KEYCODE_CAMERA -> "CAMERA"
        KEYCODE_ENTER -> "ENTER"
        KEYCODE_NUMPAD_ENTER -> "NUMPAD_ENTER"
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
 * Bluetooth remote-shutter diagnostic (0.20.12, record 115).
 *
 * A 330-yen BT remote shutter (AB Shutter family) pairs as a HID
 * keyboard; the iOS button reportedly sends VOLUME_UP and the
 * Android button ENTER, but units vary. Before assigning either
 * button a job we need to know what this unit actually sends and
 * whether its VOLUME_UP can be told apart from the Atom's own
 * volume key (deviceId / InputDevice name / vendor+product).
 *
 * So HeadsetKeyService logs one "btkey:" line for each candidate
 * key and still passes the event through untouched (returns
 * false): volume control and everything else keep working while
 * we measure. This object is the pure half: candidate set, name
 * sanitising and the one-line log format, JVM-tested.
 *
 * Measured on device 2026-12-21: both buttons raise the volume.
 * A report on the same-family CW-268BT (@hitoriblog) says both
 * buttons send VOLUME_UP, but the Android button sends DOWN on
 * press and UP on release, while the iOS button sends DOWN+UP
 * together on release -- so the DOWN->UP interval (heldMs in the
 * log, eventTime-downTime) may tell the two buttons apart even
 * though the keycode is the same. That is the key measurement.
 */
object BtKeyDiag {

    /** Keys a remote shutter might plausibly send. */
    fun isCandidate(keyCode: Int): Boolean = when (keyCode) {
        HeadsetKeys.KEYCODE_VOLUME_UP,
        HeadsetKeys.KEYCODE_VOLUME_DOWN,
        HeadsetKeys.KEYCODE_ENTER,
        HeadsetKeys.KEYCODE_NUMPAD_ENTER,
        HeadsetKeys.KEYCODE_CAMERA,
        HeadsetKeys.KEYCODE_DPAD_CENTER -> true
        else -> false
    }

    /**
     * InputDevice names are device-controlled text; keep only
     * [A-Za-z0-9_.-], fold everything else (spaces included) to
     * '_', cap the length, and render empty as "-". Keeps the
     * log line single-token-per-field and grep-friendly.
     */
    fun sanitizeName(raw: String?): String {
        if (raw.isNullOrEmpty()) return "-"
        val sb = StringBuilder()
        for (c in raw) {
            if (sb.length >= 40) break
            sb.append(
                if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                    c == '_' || c == '.' || c == '-'
                ) c else '_'
            )
        }
        val s = sb.toString().trim('_')
        return if (s.isEmpty()) "-" else s
    }

    private fun hexOrDash(v: Int): String =
        if (v <= 0) "-" else "0x" + v.toString(16)

    /**
     * One diagnostic line, e.g.
     * btkey: code=VOLUME_UP action=up repeat=0 heldMs=132
     *        deviceId=5 name=AB_Shutter3 vendor=0x1234
     *        product=0x5678 source=0x101
     * heldMs is eventTime-downTime: ~0 on the first DOWN, the
     * press duration on UP (and elapsed-so-far on repeat DOWNs).
     * The iOS button reportedly delivers DOWN+UP together on
     * release, so its UP heldMs should be ~0 while the Android
     * button's reflects the human press. Negative values (clock
     * oddities) clamp to 0. vendor/product <= 0 (unknown /
     * virtual device) render "-".
     */
    fun format(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        heldMs: Long,
        deviceId: Int,
        deviceName: String?,
        vendorId: Int,
        productId: Int,
        source: Int,
        prefix: String = "btkey"
    ): String {
        val act = when (action) {
            HeadsetKeys.ACTION_DOWN -> "down"
            HeadsetKeys.ACTION_UP -> "up"
            else -> "action$action"
        }
        return "$prefix: code=${HeadsetKeys.name(keyCode)} action=$act" +
            " repeat=$repeatCount heldMs=${maxOf(0L, heldMs)}" +
            " deviceId=$deviceId" +
            " name=${sanitizeName(deviceName)}" +
            " vendor=${hexOrDash(vendorId)}" +
            " product=${hexOrDash(productId)}" +
            " source=0x${source.toString(16)}"
    }
}

/**
 * Screen-off shutter capture spike (0.20.14, record 117):
 * measured 2026-12-21 that with the screen off, even with
 * USB power and the btshutter PARTIAL_WAKE_LOCK held, the
 * shutter's VOLUME_UP never reaches the accessibility key
 * filter (no btkey log, twice, 3 s hold), while screen-on
 * works instantly. Android apparently does not deliver
 * non-wake external-HID volume keys to accessibility while
 * the display is off. This diagnostic only logs stream
 * volume changes (Settings.System observer + the
 * VOLUME_CHANGED broadcast) with the interactive state, to
 * split "the system still processes the key and raises the
 * volume" from "the key is dropped entirely". Volume
 * change alone cannot give press/release or heldMs, and
 * does not fire at the volume ceiling, so even a positive
 * result is at most a wake-up trigger, not PTT.
 */
object BtVolDiag {
    /** AudioManager stream types worth watching. */
    val STREAMS = intArrayOf(3, 2, 5, 4, 1, 0)

    fun streamName(stream: Int): String = when (stream) {
        0 -> "voice_call"
        1 -> "system"
        2 -> "ring"
        3 -> "music"
        4 -> "alarm"
        5 -> "notification"
        else -> "stream$stream"
    }

    fun format(
        source: String,
        stream: Int,
        index: Int,
        maxIndex: Int,
        interactive: Boolean
    ): String =
        "btvol: source=$source stream=${streamName(stream)}" +
            " index=$index max=$maxIndex" +
            " interactive=$interactive"
}

/**
 * Bluetooth earphone media-button diagnostic (0.20.15,
 * record 118). Measured 2026-12-21: the owner connected BT
 * earphones and pressed the button; nothing happened on the
 * Atom and nothing was logged. The wired center button is
 * captured by the accessibility key filter, but a BT
 * earphone button is an AVRCP/HFP media button: Android
 * routes it to the most recent active MediaSession, and
 * this app had none (the 0.10.2/0.10.3 MediaSession spikes
 * were for the WIRED button and delivered zero events --
 * the foreground window got HEADSETHOOK instead; that does
 * not tell us where a BT AVRCP button goes).
 *
 * This spike only measures which route delivers the press:
 * (a) the accessibility filter now also logs media keys in
 * the btkey: format, and (b) a diagnostic MediaSession logs
 * onMediaButtonEvent as btmedia:. No assignment yet.
 *
 * Interference guards: the session activates ONLY while a
 * BT audio device (A2DP/SCO) is present AND no wired
 * headset is plugged in, so the wired click-to-toggle path
 * (accessibility) can never be shadowed by the session.
 * It never requests audio focus, declares a PAUSED state,
 * and only logs + consumes the media-button event, so TTS
 * playback and audio routing are untouched. The remote
 * shutter sends VOLUME_UP via HID, which media sessions do
 * not receive, so its PTT path is unaffected either.
 */
object BtMediaDiag {
    // AudioDeviceInfo types, duplicated as literals to stay
    // Android-free for JVM tests.
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8

    /** Media keys a BT earphone button might deliver. */
    fun isMediaKey(keyCode: Int): Boolean = when (keyCode) {
        HeadsetKeys.KEYCODE_HEADSETHOOK,
        HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE,
        HeadsetKeys.KEYCODE_MEDIA_PLAY,
        HeadsetKeys.KEYCODE_MEDIA_PAUSE,
        HeadsetKeys.KEYCODE_MEDIA_NEXT,
        HeadsetKeys.KEYCODE_MEDIA_PREVIOUS,
        HeadsetKeys.KEYCODE_MEDIA_STOP -> true
        else -> false
    }

    fun isBtAudioType(type: Int): Boolean =
        type == TYPE_BLUETOOTH_SCO || type == TYPE_BLUETOOTH_A2DP

    /**
     * Activate the diagnostic session? Only while BT audio
     * is present and no wired headset is plugged in (the
     * wired button belongs to the accessibility path).
     */
    fun shouldActivate(
        btAudioPresent: Boolean, wiredPlugged: Boolean
    ): Boolean = btAudioPresent && !wiredPlugged

    /** btmedia: line, same fields as btkey: (record 115). */

    fun format(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        heldMs: Long,
        deviceId: Int,
        deviceName: String?,
        vendorId: Int,
        productId: Int,
        source: Int
    ): String = BtKeyDiag.format(
        keyCode, action, repeatCount, heldMs, deviceId,
        deviceName, vendorId, productId, source, "btmedia"
    )
}

/**
 * Bluetooth earphone button assignment (0.20.16, record
 * 119; owner-approved 2026-12-21). Measured (record 118):
 * one tap = MEDIA_PLAY, right double-tap = MEDIA_NEXT,
 * left double-tap = MEDIA_PREVIOUS, all delivered to the
 * MediaSession. Assignment: PLAY toggles recording (same
 * path as the wired click, incl. alarm stop and pairing
 * confirm), NEXT cancels a running recording or stops
 * speech, PREVIOUS shoots a photo and sends it.
 * Conflicts fall to IGNORE (runtime NACKs): PLAY during a
 * recording it does not own, NEXT/PREVIOUS during alarm
 * or pairing, PREVIOUS during any recording.
 */
object BtEarphone {
    enum class Action {
        TOGGLE, CANCEL_RECORDING, STOP_SPEECH, PHOTO, IGNORE
    }

    fun decide(
        keyCode: Int,
        alarmRinging: Boolean,
        pairingAwaiting: Boolean,
        toggleRecording: Boolean,
        otherRecording: Boolean,
        swapped: Boolean = false
    ): Action = when (
        // Owner option (2026-12-21): swap right/left
        // double-tap assignments.
        if (!swapped) keyCode else when (keyCode) {
            HeadsetKeys.KEYCODE_MEDIA_NEXT ->
                HeadsetKeys.KEYCODE_MEDIA_PREVIOUS
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS ->
                HeadsetKeys.KEYCODE_MEDIA_NEXT
            else -> keyCode
        }
    ) {
        HeadsetKeys.KEYCODE_MEDIA_PLAY,
        HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE -> when {
            // onHeadsetClick owns alarm stop / pairing
            // confirm / toggle start-stop.
            alarmRinging || pairingAwaiting || toggleRecording ->
                Action.TOGGLE
            otherRecording -> Action.IGNORE
            else -> Action.TOGGLE
        }
        HeadsetKeys.KEYCODE_MEDIA_NEXT -> when {
            toggleRecording || otherRecording ->
                Action.CANCEL_RECORDING
            alarmRinging || pairingAwaiting -> Action.IGNORE
            else -> Action.STOP_SPEECH
        }
        HeadsetKeys.KEYCODE_MEDIA_PREVIOUS -> when {
            alarmRinging || pairingAwaiting ||
                toggleRecording || otherRecording -> Action.IGNORE
            else -> Action.PHOTO
        }
        else -> Action.IGNORE
    }
}

/**
 * Bluetooth remote-shutter PTT assignment (0.20.13, record
 * 116). Measured 2026-12-21 (record 115): the unit is
 * name=CW_Shutter vendor=0x248a product=0x8266 and BOTH
 * buttons send VOLUME_UP. The iOS button delivers DOWN+UP
 * together on release (heldMs fixed 37-38), the Android
 * button sends DOWN on press / UP on release (fastest press
 * 111-188 ms), so heldMs at UP tells them apart: <80 ms is
 * the iOS button, >=300 ms is a real Android-button PTT
 * hold, and 80-299 ms is too short to be speech (cancel).
 * The Atom's own volume key is mtk-kpd (0x2454/0x6500), so
 * vendor+product (name as a fallback) identifies shutter
 * events and only those are consumed; the body volume key
 * keeps working.
 *
 * Screen-off the CPU sleeps and no key event arrives
 * (measured), so a wake lock can keep the CPU schedulable:
 * [WakeMode] USB_ONLY (default) holds it while external
 * power is plugged in, ALWAYS holds it whenever the
 * accessibility capture is on, OFF never. The lock is NOT
 * gated on the shutter being present in the input-device
 * list: the shutter sleeps and drops out of that list
 * (observed 2026-12-21), and gating on presence would
 * release the lock exactly when a screen-off press needs
 * to reconnect and be delivered.
 */
object BtShutter {
    const val VENDOR_ID = 0x248a
    const val PRODUCT_ID = 0x8266
    const val DEVICE_NAME = "CW_Shutter"

    /** heldMs below this at UP = iOS button (measured 37-38). */
    const val IOS_MAX_HELD_MS = 80L
    /** heldMs at/above this at UP = PTT hold worth sending. */
    const val PTT_MIN_HELD_MS = 300L
    /** Start-beep delay after DOWN (past the iOS window). */
    const val START_BEEP_DELAY_MS = 80L

    enum class Press { IOS_BUTTON, TOO_SHORT, PTT_HOLD }

    fun classify(heldMs: Long): Press = when {
        heldMs < IOS_MAX_HELD_MS -> Press.IOS_BUTTON
        heldMs < PTT_MIN_HELD_MS -> Press.TOO_SHORT
        else -> Press.PTT_HOLD
    }

    /**
     * Is this VOLUME_UP from the shutter? Vendor+product is
     * the primary identity; the exact device name is a
     * fallback for units that report no vendor/product.
     * The body key (mtk-kpd, different vendor/product)
     * never matches.
     */
    fun isShutter(
        keyCode: Int, deviceName: String?,
        vendorId: Int, productId: Int
    ): Boolean {
        if (keyCode != HeadsetKeys.KEYCODE_VOLUME_UP) return false
        if (vendorId == VENDOR_ID && productId == PRODUCT_ID) {
            return true
        }
        return BtKeyDiag.sanitizeName(deviceName) == DEVICE_NAME
    }

    /** Wake-lock standby mode (settings choice list). */
    enum class WakeMode(val prefValue: String, val labelJa: String) {
        OFF("off", "使わない"),
        USB_ONLY("usb", "USB接続中のみ"),
        ALWAYS("always", "常時");

        companion object {
            fun normalize(value: String?): WakeMode =
                values().firstOrNull { it.prefValue == value }
                    ?: USB_ONLY
        }
    }

    /**
     * Hold the standby wake lock? Accessibility capture must
     * be on (otherwise no key event can arrive anyway);
     * USB_ONLY additionally needs external power plugged.
     * Shutter presence deliberately does not gate (see the
     * object comment: it sleeps out of the device list).
     */
    fun shouldHoldWakeLock(
        mode: WakeMode, plugged: Boolean,
        accessibilityEnabled: Boolean
    ): Boolean {
        if (!accessibilityEnabled) return false
        return when (mode) {
            WakeMode.OFF -> false
            WakeMode.USB_ONLY -> plugged
            WakeMode.ALWAYS -> true
        }
    }

    /** iOS-button action, decided by context at UP. */
    enum class IosAction { CAMERA_SHUTTER, STOP_SPEECH }

    fun iosAction(cameraScreenOpen: Boolean): IosAction =
        if (cameraScreenOpen) IosAction.CAMERA_SHUTTER
        else IosAction.STOP_SPEECH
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
 * Bridge between HeadsetKeyService (the AccessibilityService)
 * and the runtime. The runtime installs [listener] while it
 * runs; the service forwards center-button events here.
 * (Until 0.12.x a manifest media-button receiver also fed this
 * bridge; that dead route was removed in 0.13.0.)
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

    /**
     * 0.20.13: BT remote-shutter VOLUME_UP events (record
     * 116). HeadsetKeyService forwards only events BtShutter
     * identifies as the shutter's; the runtime owns the
     * provisional-recording state machine. Returns true when
     * consumed (volume must not change).
     */
    @Volatile
    var btShutterListener: ((
        action: Int, repeatCount: Int, heldMs: Long
    ) -> Boolean)? = null

    /**
     * 0.20.13: iOS-button camera shutter. MainActivity
     * installs this while alive; returns true when the
     * camera screen was open and the shutter fired (or a
     * recording toggled), false to fall back to stopping
     * speech. Called on the runtime worker thread; the
     * Activity hops to its UI thread itself.
     */
    @Volatile
    var cameraShutterHandler: (() -> Boolean)? = null

    /** 0.20.13: camera screen currently open + resumed. */
    @Volatile
    var cameraScreenOpen: (() -> Boolean)? = null

    /**
     * 0.20.16: BT earphone left-double-tap photo (record
     * 119). MainActivity installs this while alive; the
     * handler shoots + sends a photo without opening the
     * camera screen (or fires the shutter when it is open)
     * and reports completion via the callback (true =
     * sent/queued). Returns false when it cannot shoot
     * now (activity paused, no permission, already
     * shooting). Called on the runtime worker thread; the
     * Activity hops to its UI thread itself.
     */
    @Volatile
    var btEarphonePhotoHandler: (((Boolean) -> Unit) -> Boolean)? =
        null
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

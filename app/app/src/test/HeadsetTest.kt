package jp.poi.atomgadget

import kotlin.system.exitProcess

/**
 * Headset-spike JVM tests: the pure logic in HeadsetSpike.kt
 * (keycode naming, press tracking/formatting). The MediaSession
 * routing itself is judged on device (035-HEADSET-SPIKE.md).
 */
private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

fun main() {
    // Naming
    check("name: headset hook",
        HeadsetKeys.name(HeadsetKeys.KEYCODE_HEADSETHOOK) == "HEADSETHOOK")
    check("name: play/pause",
        HeadsetKeys.name(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE) == "MEDIA_PLAY_PAUSE")
    check("name: unknown falls back",
        HeadsetKeys.name(999) == "KEY_999")
    check("action: down", HeadsetKeys.actionName(HeadsetKeys.ACTION_DOWN) == "DOWN")
    check("action: up", HeadsetKeys.actionName(HeadsetKeys.ACTION_UP) == "UP")
    check("action: unknown", HeadsetKeys.actionName(2) == "ACTION_2")

    val hook = HeadsetKeys.KEYCODE_HEADSETHOOK
    val t = HeadsetPressTracker()

    // Clean DOWN/UP pair: held time from eventTime delta.
    val down = t.onEvent(hook, HeadsetKeys.ACTION_DOWN, 0, 1_000L, "session")
    check("down: press start", down.contains("press start"))
    check("down: tracked pressed", t.isPressed(hook))
    val up = t.onEvent(hook, HeadsetKeys.ACTION_UP, 0, 1_450L, "session")
    check("up: held 450ms", up.contains("held=450ms"))
    check("up: no longer pressed", !t.isPressed(hook))

    // Long press with auto-repeat DOWNs: repeats report elapsed,
    // final UP still measures from the first DOWN.
    t.onEvent(hook, HeadsetKeys.ACTION_DOWN, 0, 2_000L, "session")
    val repeat = t.onEvent(hook, HeadsetKeys.ACTION_DOWN, 1, 2_500L, "session")
    check("repeat down: held so far", repeat.contains("held=500ms"))
    val longUp = t.onEvent(hook, HeadsetKeys.ACTION_UP, 0, 3_200L, "session")
    check("long up: held from first down", longUp.contains("held=1200ms"))

    // UP without DOWN (stack delivered click only): flagged.
    val orphan = t.onEvent(hook, HeadsetKeys.ACTION_UP, 0, 5_000L, "receiver")
    check("orphan up: no DOWN seen", orphan.contains("no DOWN seen"))
    check("orphan up: source shown", orphan.contains("via=receiver"))

    // Keys tracked independently.
    t.onEvent(HeadsetKeys.KEYCODE_VOLUME_UP, HeadsetKeys.ACTION_DOWN, 0, 6_000L, "session")
    check("independent: volume pressed",
        t.isPressed(HeadsetKeys.KEYCODE_VOLUME_UP))
    check("independent: hook not pressed", !t.isPressed(hook))

    // Spike 3: center-button interception scope. Volume keys
    // must NOT be intercepted (volume control keeps working).
    check("center: headset hook",
        HeadsetKeys.isCenterButton(HeadsetKeys.KEYCODE_HEADSETHOOK))
    check("center: play/pause",
        HeadsetKeys.isCenterButton(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE))
    check("center: volume up passes",
        !HeadsetKeys.isCenterButton(HeadsetKeys.KEYCODE_VOLUME_UP))
    check("center: volume down passes",
        !HeadsetKeys.isCenterButton(HeadsetKeys.KEYCODE_VOLUME_DOWN))
    check("center: next passes",
        !HeadsetKeys.isCenterButton(HeadsetKeys.KEYCODE_MEDIA_NEXT))
    check("center: unknown passes",
        !HeadsetKeys.isCenterButton(999))

    // Spike 3: accessibility enabled-state parsing
    // (Settings.Secure ENABLED_ACCESSIBILITY_SERVICES forms).
    val pkg = "jp.poi.atomgadget"
    val cls = ".HeadsetKeyService"
    check("a11y: null list",
        !AccessibilityState.isEnabled(null, pkg, cls))
    check("a11y: empty list",
        !AccessibilityState.isEnabled("", pkg, cls))
    check("a11y: short form",
        AccessibilityState.isEnabled("$pkg/.HeadsetKeyService", pkg, cls))
    check("a11y: long form",
        AccessibilityState.isEnabled(
            "$pkg/jp.poi.atomgadget.HeadsetKeyService", pkg, cls))
    check("a11y: among others",
        AccessibilityState.isEnabled(
            "com.example/.Foo:$pkg/.HeadsetKeyService:com.other/.Bar",
            pkg, cls))
    check("a11y: other app only",
        !AccessibilityState.isEnabled("com.example/.HeadsetKeyService", pkg, cls))
    check("a11y: other class only",
        !AccessibilityState.isEnabled("$pkg/.OtherService", pkg, cls))

    // Spike 3: accessibility-sourced press formatting.
    val at = HeadsetPressTracker()
    at.onEvent(hook, HeadsetKeys.ACTION_DOWN, 0, 10_000L, "accessibility")
    val aUp = at.onEvent(hook, HeadsetKeys.ACTION_UP, 0, 12_000L, "accessibility")
    check("a11y press: held 2000ms", aUp.contains("held=2000ms"))
    check("a11y press: source shown", aUp.contains("via=accessibility"))

    // Production (0.11.0): PTT gate. Only accessibility center
    // button events act; repeats and orphan UPs never do.
    val pp = HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE
    check("gate: a11y down acts",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_DOWN, 0,
            "accessibility", alreadyPressed = false) ==
            HeadsetPttGate.Action.DOWN)
    check("gate: a11y up after down acts",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_UP, 0,
            "accessibility", alreadyPressed = true) ==
            HeadsetPttGate.Action.UP)
    check("gate: orphan up ignored",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_UP, 0,
            "accessibility", alreadyPressed = false) ==
            HeadsetPttGate.Action.NONE)
    check("gate: repeat down ignored",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_DOWN, 1,
            "accessibility", alreadyPressed = true) ==
            HeadsetPttGate.Action.NONE)
    check("gate: second down while pressed ignored",
        HeadsetPttGate.decide(pp, HeadsetKeys.ACTION_DOWN, 0,
            "accessibility", alreadyPressed = true) ==
            HeadsetPttGate.Action.NONE)
    check("gate: up under other center code acts",
        HeadsetPttGate.decide(pp, HeadsetKeys.ACTION_UP, 0,
            "accessibility", alreadyPressed = true) ==
            HeadsetPttGate.Action.UP)
    check("gate: session source never acts",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_DOWN, 0,
            "session", alreadyPressed = false) ==
            HeadsetPttGate.Action.NONE)
    check("gate: receiver source never acts",
        HeadsetPttGate.decide(hook, HeadsetKeys.ACTION_DOWN, 0,
            "receiver", alreadyPressed = false) ==
            HeadsetPttGate.Action.NONE)
    check("gate: volume never acts",
        HeadsetPttGate.decide(HeadsetKeys.KEYCODE_VOLUME_UP,
            HeadsetKeys.ACTION_DOWN, 0,
            "accessibility", alreadyPressed = false) ==
            HeadsetPttGate.Action.NONE)
    check("gate: unknown action ignored",
        HeadsetPttGate.decide(hook, 2, 0,
            "accessibility", alreadyPressed = true) ==
            HeadsetPttGate.Action.NONE)

    // Tracker forget: cross-code UP cleanup leaves nothing stale.
    val ft = HeadsetPressTracker()
    ft.onEvent(hook, HeadsetKeys.ACTION_DOWN, 0, 20_000L, "accessibility")
    ft.forget(hook)
    check("forget: press cleared", !ft.isPressed(hook))

    // Plug detection helpers.
    check("plug: wired headset type",
        HeadsetPlug.isWiredType(HeadsetPlug.TYPE_WIRED_HEADSET))
    check("plug: wired headphones type",
        HeadsetPlug.isWiredType(HeadsetPlug.TYPE_WIRED_HEADPHONES))
    check("plug: speaker not wired", !HeadsetPlug.isWiredType(2))
    check("plug: state 1 plugged", HeadsetPlug.pluggedFromPlugState(1))
    check("plug: state 0 unplugged", !HeadsetPlug.pluggedFromPlugState(0))
    check("plug: mic extra 1", HeadsetPlug.micFromPlugExtra(1))
    check("plug: mic extra 0", !HeadsetPlug.micFromPlugExtra(0))

    // Wake-lock policy: only plugged + accessibility enabled.
    check("wake: plugged+a11y holds",
        HeadsetWakePolicy.shouldHold(plugged = true, accessibilityEnabled = true))
    check("wake: plugged, a11y off releases",
        !HeadsetWakePolicy.shouldHold(plugged = true, accessibilityEnabled = false))
    check("wake: unplugged, a11y on releases",
        !HeadsetWakePolicy.shouldHold(plugged = false, accessibilityEnabled = true))
    check("wake: neither releases",
        !HeadsetWakePolicy.shouldHold(plugged = false, accessibilityEnabled = false))

    // Toggle recording (0.11.2): click starts, click stops;
    // confirm precedence; PTT-active ignore; external ends.
    val tm = HeadsetToggleMachine()
    check("toggle: initially idle", !tm.recording)
    check("toggle: external end while idle is none",
        tm.onExternalEnd() == HeadsetToggleMachine.EndAction.NONE)
    check("toggle: click starts",
        tm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.START)
    check("toggle: recording after start", tm.recording)
    check("toggle: click stops",
        tm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.STOP)
    check("toggle: idle after stop", !tm.recording)
    check("toggle: external end after stop is none",
        tm.onExternalEnd() == HeadsetToggleMachine.EndAction.NONE)

    // Confirm precedence: click confirms, never toggles —
    // neither starting under the prompt nor stopping a
    // recording already running.
    val cm = HeadsetToggleMachine()
    check("toggle: click during confirm confirms",
        cm.onClick(pairingAwaiting = true, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.CONFIRM)
    check("toggle: confirm does not start recording", !cm.recording)
    cm.onClick(pairingAwaiting = false, pttTurnActive = false)
    check("toggle: click during confirm keeps recording",
        cm.onClick(pairingAwaiting = true, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.CONFIRM && cm.recording)
    check("toggle: next click stops after confirm",
        cm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.STOP)

    // Side-PTT hold owns its turn: headset click ignored,
    // and does not latch recording state.
    val pm = HeadsetToggleMachine()
    check("toggle: click during PTT turn ignored",
        pm.onClick(pairingAwaiting = false, pttTurnActive = true) ==
            HeadsetToggleMachine.ClickAction.IGNORE_PTT_ACTIVE)
    check("toggle: ignore does not start recording", !pm.recording)
    check("toggle: click after PTT turn starts",
        pm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.START)

    // External ends (cap / unplug / side-PTT press): stop+send
    // once, idempotent afterwards, next click starts fresh.
    check("toggle: external end stops+sends",
        pm.onExternalEnd() == HeadsetToggleMachine.EndAction.STOP_SEND)
    check("toggle: external end idempotent",
        pm.onExternalEnd() == HeadsetToggleMachine.EndAction.NONE)
    check("toggle: click after external end starts",
        pm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.START)

    // Start failure rolls back: next click retries START.
    val fm = HeadsetToggleMachine()
    fm.onClick(pairingAwaiting = false, pttTurnActive = false)
    fm.onStartFailed()
    check("toggle: start failure rolls back", !fm.recording)
    check("toggle: click after start failure retries start",
        fm.onClick(pairingAwaiting = false, pttTurnActive = false) ==
            HeadsetToggleMachine.ClickAction.START)

    // Beep PCM (0.11.3): lengths, amplitude, fade, stop gap.
    val start = BeepTone.render(BeepTone.Kind.START)
    check("beep: start length 150ms",
        start.size == BeepTone.SAMPLE_RATE * 150 / 1000)
    check("beep: start peak near half scale",
        start.maxOf { kotlin.math.abs(it.toInt()) } in 15000..BeepTone.AMPLITUDE)
    check("beep: start fades in from ~0", kotlin.math.abs(start[0].toInt()) < 100)
    check("beep: start fades out to ~0",
        kotlin.math.abs(start[start.size - 1].toInt()) < 100)
    val stop = BeepTone.render(BeepTone.Kind.STOP)
    check("beep: stop length 320ms",
        stop.size == BeepTone.SAMPLE_RATE * 320 / 1000)
    val gapMid = BeepTone.SAMPLE_RATE * 160 / 1000
    check("beep: stop gap is silent", stop[gapMid].toInt() == 0)
    val nack = BeepTone.render(BeepTone.Kind.NACK)
    check("beep: nack length 250ms",
        nack.size == BeepTone.SAMPLE_RATE * 250 / 1000)
    check("beep: labels", BeepTone.Kind.START.label == "start" &&
        BeepTone.Kind.STOP.label == "stop" &&
        BeepTone.Kind.NACK.label == "nack")

    // Accessibility-off prompt (0.11.4).
    check("prompt: plugged + off shows",
        AccessibilityPromptPolicy.shouldShow(plugged = true, accessibilityEnabled = false))
    check("prompt: plugged + on hides",
        !AccessibilityPromptPolicy.shouldShow(plugged = true, accessibilityEnabled = true))
    check("prompt: unplugged + off hides (no nag)",
        !AccessibilityPromptPolicy.shouldShow(plugged = false, accessibilityEnabled = false))
    check("prompt: unplugged + on hides",
        !AccessibilityPromptPolicy.shouldShow(plugged = false, accessibilityEnabled = true))
    val pn = AccessibilityPromptNotifier()
    check("prompt notify: unplugged no fire", !pn.onState(false, false))
    check("prompt notify: plug with off fires", pn.onState(true, false))
    check("prompt notify: refresh no refire", !pn.onState(true, false))
    check("prompt notify: enable no fire", !pn.onState(true, true))
    check("prompt notify: disable same plug no refire", !pn.onState(true, false))
    check("prompt notify: unplug no fire", !pn.onState(false, false))
    check("prompt notify: replug fires again", pn.onState(true, false))
    val pn2 = AccessibilityPromptNotifier()
    check("prompt notify: plug with on no fire", !pn2.onState(true, true))
    check("prompt notify: turned off while plugged fires", pn2.onState(true, false))
    check("prompt notify: still once", !pn2.onState(true, false))

    // BT remote-shutter diagnostic (0.20.12, record 115).
    check("btkey: volume up candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_VOLUME_UP))
    check("btkey: volume down candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_VOLUME_DOWN))
    check("btkey: enter candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_ENTER))
    check("btkey: numpad enter candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_NUMPAD_ENTER))
    check("btkey: camera candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_CAMERA))
    check("btkey: dpad center candidate",
        BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_DPAD_CENTER))
    check("btkey: headset hook not candidate",
        !BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_HEADSETHOOK))
    check("btkey: play/pause not candidate",
        !BtKeyDiag.isCandidate(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE))
    check("btkey: unknown not candidate", !BtKeyDiag.isCandidate(999))
    check("btkey: name enter",
        HeadsetKeys.name(HeadsetKeys.KEYCODE_ENTER) == "ENTER")
    check("btkey: name camera",
        HeadsetKeys.name(HeadsetKeys.KEYCODE_CAMERA) == "CAMERA")

    check("btkey sanitize: null", BtKeyDiag.sanitizeName(null) == "-")
    check("btkey sanitize: empty", BtKeyDiag.sanitizeName("") == "-")
    check("btkey sanitize: spaces folded",
        BtKeyDiag.sanitizeName("AB Shutter3") == "AB_Shutter3")
    check("btkey sanitize: symbols folded and trimmed",
        BtKeyDiag.sanitizeName("  BT-Remote (v2)! ") == "BT-Remote__v2")
    check("btkey sanitize: length capped",
        BtKeyDiag.sanitizeName("A".repeat(60)).length == 40)
    check("btkey sanitize: all symbols",
        BtKeyDiag.sanitizeName("!!!") == "-")

    val btLine = BtKeyDiag.format(
        HeadsetKeys.KEYCODE_VOLUME_UP, HeadsetKeys.ACTION_UP, 0, 132L,
        5, "AB Shutter3", 0x1234, 0x5678, 0x101
    )
    check("btkey format: exact line", btLine ==
        "btkey: code=VOLUME_UP action=up repeat=0 heldMs=132 deviceId=5" +
        " name=AB_Shutter3 vendor=0x1234 product=0x5678 source=0x101")
    val btUnknown = BtKeyDiag.format(
        HeadsetKeys.KEYCODE_ENTER, HeadsetKeys.ACTION_UP, 2, 0L,
        -1, null, 0, -1, 0x1000011
    )
    check("btkey format: unknown device dashes",
        btUnknown.contains("code=ENTER action=up repeat=2 heldMs=0") &&
            btUnknown.contains("name=- vendor=- product=-") &&
            btUnknown.contains("source=0x1000011"))
    check("btkey format: odd action",
        BtKeyDiag.format(HeadsetKeys.KEYCODE_CAMERA, 2, 0, 5L, 1, "x", 1, 1, 1)
            .contains("action=action2"))
    check("btkey format: negative heldMs clamped",
        BtKeyDiag.format(
            HeadsetKeys.KEYCODE_VOLUME_UP, HeadsetKeys.ACTION_DOWN, 0, -7L,
            1, "x", 1, 1, 1
        ).contains("heldMs=0"))

    // BT shutter PTT assignment (0.20.13, record 116):
    // heldMs classification at the measured boundaries.
    check("btshutter classify: iOS 37ms",
        BtShutter.classify(37L) == BtShutter.Press.IOS_BUTTON)
    check("btshutter classify: 79ms iOS",
        BtShutter.classify(79L) == BtShutter.Press.IOS_BUTTON)
    check("btshutter classify: 80ms too short",
        BtShutter.classify(80L) == BtShutter.Press.TOO_SHORT)
    check("btshutter classify: Android fastest 111ms too short",
        BtShutter.classify(111L) == BtShutter.Press.TOO_SHORT)
    check("btshutter classify: 299ms too short",
        BtShutter.classify(299L) == BtShutter.Press.TOO_SHORT)
    check("btshutter classify: 300ms PTT",
        BtShutter.classify(300L) == BtShutter.Press.PTT_HOLD)
    check("btshutter classify: long hold PTT",
        BtShutter.classify(1650L) == BtShutter.Press.PTT_HOLD)

    // Shutter identity: vendor+product primary, name fallback,
    // body volume key (mtk-kpd) never matches.
    check("btshutter id: vendor+product",
        BtShutter.isShutter(
            HeadsetKeys.KEYCODE_VOLUME_UP, "whatever",
            0x248a, 0x8266))
    check("btshutter id: name fallback",
        BtShutter.isShutter(
            HeadsetKeys.KEYCODE_VOLUME_UP, "CW_Shutter", 0, 0))
    check("btshutter id: body key rejected",
        !BtShutter.isShutter(
            HeadsetKeys.KEYCODE_VOLUME_UP, "mtk-kpd",
            0x2454, 0x6500))
    check("btshutter id: wrong key rejected",
        !BtShutter.isShutter(
            HeadsetKeys.KEYCODE_VOLUME_DOWN, "CW_Shutter",
            0x248a, 0x8266))
    check("btshutter id: vendor only rejected",
        !BtShutter.isShutter(
            HeadsetKeys.KEYCODE_VOLUME_UP, "other",
            0x248a, 0x9999))

    // Wake mode normalize + hold policy.
    check("btshutter mode: default usb",
        BtShutter.WakeMode.normalize(null) ==
            BtShutter.WakeMode.USB_ONLY)
    check("btshutter mode: junk usb",
        BtShutter.WakeMode.normalize("junk") ==
            BtShutter.WakeMode.USB_ONLY)
    check("btshutter mode: off",
        BtShutter.WakeMode.normalize("off") ==
            BtShutter.WakeMode.OFF)
    check("btshutter mode: always",
        BtShutter.WakeMode.normalize("always") ==
            BtShutter.WakeMode.ALWAYS)
    check("btshutter wake: usb plugged a11y",
        BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.USB_ONLY, true, true))
    check("btshutter wake: usb unplugged",
        !BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.USB_ONLY, false, true))
    check("btshutter wake: usb a11y off",
        !BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.USB_ONLY, true, false))
    check("btshutter wake: always unplugged",
        BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.ALWAYS, false, true))
    check("btshutter wake: always a11y off",
        !BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.ALWAYS, false, false))
    check("btshutter wake: off never",
        !BtShutter.shouldHoldWakeLock(
            BtShutter.WakeMode.OFF, true, true))

    // iOS action by context.
    check("btshutter ios: camera open",
        BtShutter.iosAction(true) ==
            BtShutter.IosAction.CAMERA_SHUTTER)
    check("btshutter ios: camera closed",
        BtShutter.iosAction(false) ==
            BtShutter.IosAction.STOP_SPEECH)

    // 0.20.14: screen-off volume diag format (record 117).
    check("btvol stream names",
        BtVolDiag.streamName(3) == "music" &&
        BtVolDiag.streamName(2) == "ring" &&
        BtVolDiag.streamName(99) == "stream99")
    check("btvol format",
        BtVolDiag.format("observer", 3, 7, 15, false) ==
            "btvol: source=observer stream=music index=7" +
            " max=15 interactive=false")
    check("btvol streams include music first",
        BtVolDiag.STREAMS.first() == 3)

    // 0.20.15: BT earphone media-button diag (record 118).
    check("btmedia: headset hook is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_HEADSETHOOK))
    check("btmedia: play/pause is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE))
    check("btmedia: play is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_PLAY))
    check("btmedia: pause is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_PAUSE))
    check("btmedia: next is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_NEXT))
    check("btmedia: previous is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_PREVIOUS))
    check("btmedia: stop is media key",
        BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_MEDIA_STOP))
    check("btmedia: volume up not media key",
        !BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_VOLUME_UP))
    check("btmedia: enter not media key",
        !BtMediaDiag.isMediaKey(HeadsetKeys.KEYCODE_ENTER))
    check("btmedia: sco type",
        BtMediaDiag.isBtAudioType(BtMediaDiag.TYPE_BLUETOOTH_SCO))
    check("btmedia: a2dp type",
        BtMediaDiag.isBtAudioType(BtMediaDiag.TYPE_BLUETOOTH_A2DP))
    check("btmedia: wired type not bt",
        !BtMediaDiag.isBtAudioType(HeadsetPlug.TYPE_WIRED_HEADSET))
    check("btmedia: activate bt only",
        BtMediaDiag.shouldActivate(true, false))
    check("btmedia: wired plugged blocks",
        !BtMediaDiag.shouldActivate(true, true))
    check("btmedia: no bt no session",
        !BtMediaDiag.shouldActivate(false, false))
    check("btmedia format: prefix and fields",
        BtMediaDiag.format(
            HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE,
            HeadsetKeys.ACTION_DOWN, 0, 0L,
            9, "BT Earphones", 0, 0, 0x101
        ) == "btmedia: code=MEDIA_PLAY_PAUSE action=down repeat=0" +
            " heldMs=0 deviceId=9 name=BT_Earphones" +
            " vendor=- product=- source=0x101")

    // 0.20.16: BT earphone assignment (record 119).
    fun btDecide(
        key: Int, alarm: Boolean = false,
        pairing: Boolean = false, toggle: Boolean = false,
        other: Boolean = false
    ) = BtEarphone.decide(key, alarm, pairing, toggle, other)
    check("btear: play toggles idle",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY) ==
            BtEarphone.Action.TOGGLE)
    check("btear: play toggles stop own recording",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY, toggle = true) ==
            BtEarphone.Action.TOGGLE)
    check("btear: play alarm stops via toggle path",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY, alarm = true) ==
            BtEarphone.Action.TOGGLE)
    check("btear: play pairing confirms via toggle path",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY, pairing = true) ==
            BtEarphone.Action.TOGGLE)
    check("btear: play ignored during other recording",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY, other = true) ==
            BtEarphone.Action.IGNORE)
    check("btear: play-pause also toggles",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PLAY_PAUSE) ==
            BtEarphone.Action.TOGGLE)
    check("btear: next stops speech idle",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_NEXT) ==
            BtEarphone.Action.STOP_SPEECH)
    check("btear: next cancels toggle recording",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_NEXT, toggle = true) ==
            BtEarphone.Action.CANCEL_RECORDING)
    check("btear: next cancels other recording",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_NEXT, other = true) ==
            BtEarphone.Action.CANCEL_RECORDING)
    check("btear: next ignored during alarm",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_NEXT, alarm = true) ==
            BtEarphone.Action.IGNORE)
    check("btear: next ignored during pairing",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_NEXT, pairing = true) ==
            BtEarphone.Action.IGNORE)
    check("btear: previous shoots photo idle",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_PREVIOUS) ==
            BtEarphone.Action.PHOTO)
    check("btear: previous ignored while recording",
        btDecide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS, toggle = true
        ) == BtEarphone.Action.IGNORE)
    check("btear: previous ignored during other recording",
        btDecide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS, other = true
        ) == BtEarphone.Action.IGNORE)
    check("btear: previous ignored during alarm",
        btDecide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS, alarm = true
        ) == BtEarphone.Action.IGNORE)
    check("btear: previous ignored during pairing",
        btDecide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS, pairing = true
        ) == BtEarphone.Action.IGNORE)
    check("btear: unknown key ignored",
        btDecide(HeadsetKeys.KEYCODE_MEDIA_STOP) ==
            BtEarphone.Action.IGNORE)
    check("btear swap: next shoots photo",
        BtEarphone.decide(
            HeadsetKeys.KEYCODE_MEDIA_NEXT,
            false, false, false, false, swapped = true
        ) == BtEarphone.Action.PHOTO)
    check("btear swap: previous stops speech",
        BtEarphone.decide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS,
            false, false, false, false, swapped = true
        ) == BtEarphone.Action.STOP_SPEECH)
    check("btear swap: previous cancels recording",
        BtEarphone.decide(
            HeadsetKeys.KEYCODE_MEDIA_PREVIOUS,
            false, false, true, false, swapped = true
        ) == BtEarphone.Action.CANCEL_RECORDING)
    check("btear swap: next ignored while recording",
        BtEarphone.decide(
            HeadsetKeys.KEYCODE_MEDIA_NEXT,
            false, false, true, false, swapped = true
        ) == BtEarphone.Action.IGNORE)
    check("btear swap: play unchanged",
        BtEarphone.decide(
            HeadsetKeys.KEYCODE_MEDIA_PLAY,
            false, false, false, false, swapped = true
        ) == BtEarphone.Action.TOGGLE)

    println("checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}

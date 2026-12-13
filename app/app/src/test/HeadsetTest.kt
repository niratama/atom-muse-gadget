package jp.poi.atomgadget

import kotlin.system.exitProcess

/**
 * Headset-spike JVM tests: the pure logic in HeadsetSpike.kt
 * (keycode naming, press tracking/formatting). The MediaSession
 * routing itself is judged on device (35-HEADSET-SPIKE.md).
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

    // Spike 2 claim helpers: focus-change naming + claim label.
    check("focus: gain",
        HeadsetClaim.focusChangeName(HeadsetClaim.FOCUS_GAIN) == "GAIN")
    check("focus: loss",
        HeadsetClaim.focusChangeName(HeadsetClaim.FOCUS_LOSS) == "LOSS")
    check("focus: loss transient duck",
        HeadsetClaim.focusChangeName(HeadsetClaim.FOCUS_LOSS_TRANSIENT_CAN_DUCK) ==
            "LOSS_TRANSIENT_CAN_DUCK")
    check("focus: unknown",
        HeadsetClaim.focusChangeName(99) == "FOCUS_99")
    check("claim: playing label",
        HeadsetClaim.claimLabel(true) == "PLAYING+focus")
    check("claim: paused label",
        HeadsetClaim.claimLabel(false) == "PAUSED")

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

    println("checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}

package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    fun r(wifi: Boolean, rec: Boolean, wait: Boolean, speak: Boolean) =
        AvatarResolver.resolve(wifi, rec, wait, speak)

    check("dark when wifi down idle", r(false, false, false, false) == AvatarState.DARK)
    check("idle when wifi up", r(true, false, false, false) == AvatarState.IDLE)
    check("recording wins over all", r(true, true, true, true) == AvatarState.RECORDING)
    check("recording even wifi down (BLE)", r(false, true, false, false) == AvatarState.RECORDING)
    check("speaking over waiting", r(true, false, true, true) == AvatarState.SPEAKING)
    check("waiting over idle", r(true, false, true, false) == AvatarState.WAITING)
    check("waiting over dark", r(false, false, true, false) == AvatarState.WAITING)
    check("speaking over dark", r(false, false, false, true) == AvatarState.SPEAKING)
    // 0.13.9 per-state placeholder assignment: thinking /
    // speaking / idle / recording all distinct.
    check("assets", AvatarState.IDLE.asset == "goma_idle.png" &&
        AvatarState.RECORDING.asset == "goma_waking.png" &&
        AvatarState.WAITING.asset == "goma_working.png" &&
        AvatarState.SPEAKING.asset == "goma_making.png" &&
        AvatarState.DARK.asset == "goma_dark.png" &&
        AvatarState.PAIRING.asset == "goma_milestone.png" &&
        AvatarState.SCREENSAVER.asset == "avatar/screensaver.png")
    check("core states distinct assets",
        setOf(AvatarState.RECORDING, AvatarState.WAITING,
            AvatarState.SPEAKING, AvatarState.IDLE)
            .map { it.asset }.toSet().size == 4)
    check("pairing label", AvatarState.PAIRING.labelJa == "ペアリング待ち")
    check("screensaver label hidden",
        AvatarState.SCREENSAVER.labelJa == null)
    check("pairing mild bob",
        AvatarMotion.bobDp(AvatarState.PAIRING, 550) != 0f)
    check("screensaver static",
        AvatarMotion.bobDp(AvatarState.SCREENSAVER, 550) == 0f)
    check("labels", AvatarState.DARK.label == "dark")
    // 0.12.3 framing: recording upper-body 1.5x, idle full-body.
    check("zoom recording upper-body", AvatarZoom.targetScale(AvatarState.RECORDING) == 1.5f)
    check("zoom normal idle", AvatarZoom.targetScale(AvatarState.IDLE) == 1.0f)
    check("zoom normal speaking", AvatarZoom.targetScale(AvatarState.SPEAKING) == 1.0f)
    check("zoom normal dark", AvatarZoom.targetScale(AvatarState.DARK) == 1.0f)
    check("pulse silent", AvatarZoom.scaleForLevel(0f) == 1.5f)
    check("pulse full", AvatarZoom.scaleForLevel(1f) == 1.55f)
    check("pulse clamped high", AvatarZoom.scaleForLevel(2f) == 1.55f)
    check("pulse clamped low", AvatarZoom.scaleForLevel(-1f) == 1.5f)
    check("pivot recording upper", AvatarZoom.pivotYFraction(AvatarState.RECORDING) == 0.32f)
    check("pivot idle center", AvatarZoom.pivotYFraction(AvatarState.IDLE) == 0.5f)

    // Motion (0.12.3): bob/sway/nod/swap pure math.
    fun near(a: Float, b: Float) = kotlin.math.abs(a - b) < 0.01f
    check("idle bob zero at t0", near(AvatarMotion.bobDp(AvatarState.IDLE, 0), 0f))
    check("idle bob peak quarter period",
        near(AvatarMotion.bobDp(AvatarState.IDLE, 650), AvatarMotion.IDLE_BOB_AMPLITUDE_DP))
    check("idle bob bounded",
        (0..2600 step 100).all {
            kotlin.math.abs(AvatarMotion.bobDp(AvatarState.IDLE, it.toLong())) <=
                AvatarMotion.IDLE_BOB_AMPLITUDE_DP + 0.01f
        })
    check("mild bob smaller",
        AvatarMotion.MILD_BOB_AMPLITUDE_DP < AvatarMotion.IDLE_BOB_AMPLITUDE_DP)
    check("waiting bob nonzero somewhere",
        (0..2200 step 100).any {
            kotlin.math.abs(AvatarMotion.bobDp(AvatarState.WAITING, it.toLong())) > 0.5f
        })
    check("recording no bob", AvatarMotion.bobDp(AvatarState.RECORDING, 650) == 0f)
    check("dark static bob", AvatarMotion.bobDp(AvatarState.DARK, 650) == 0f)
    check("dark static sway", AvatarMotion.swayDeg(AvatarState.DARK, 850) == 0f)
    check("idle sway peak",
        near(AvatarMotion.swayDeg(AvatarState.IDLE, 850),
            AvatarMotion.IDLE_TILT_AMPLITUDE_DEG))
    check("recording no sway", AvatarMotion.swayDeg(AvatarState.RECORDING, 850) == 0f)
    check("nod quiet", AvatarMotion.nodDeg(0f) == AvatarMotion.NOD_QUIET_DEG)
    check("nod loud", AvatarMotion.nodDeg(1f) == AvatarMotion.NOD_LOUD_DEG)
    check("nod mid", near(AvatarMotion.nodDeg(0.5f), 0.5f))
    check("nod clamped", AvatarMotion.nodDeg(2f) == AvatarMotion.NOD_LOUD_DEG &&
        AvatarMotion.nodDeg(-1f) == AvatarMotion.NOD_QUIET_DEG)
    check("swap delay min", AvatarMotion.swapDelayMs(0f) == 20_000L)
    check("swap delay max bounded",
        AvatarMotion.swapDelayMs(1f) in 39_000L..40_000L)
    check("swap delay mid", AvatarMotion.swapDelayMs(0.5f) == 30_000L)
    check("variant assets", AvatarMotion.IDLE_VARIANT_ASSETS ==
        listOf("goma_base.png"))
    check("variant index range",
        (0..10).all { AvatarMotion.variantIndex(it / 10f, -1) == 0 })

    // 0.13.0: waking (wake-from-sleep) + working (Wi-Fi
    // connecting) states and the state label.
    check("waking asset", AvatarState.WAKING.asset == "goma_waking.png")
    check("working asset", AvatarState.WORKING.asset == "goma_working.png")
    check("waking over idle/dark",
        AvatarResolver.resolve(true, false, false, false, waking = true) ==
            AvatarState.WAKING &&
        AvatarResolver.resolve(false, false, false, false, waking = true) ==
            AvatarState.WAKING)
    check("working while connecting",
        AvatarResolver.resolve(false, false, false, false,
            wifiConnecting = true) == AvatarState.WORKING)
    check("recording/speaking/waiting over waking+working",
        AvatarResolver.resolve(false, true, false, false,
            waking = true, wifiConnecting = true) ==
            AvatarState.RECORDING &&
        AvatarResolver.resolve(false, false, false, true,
            waking = true, wifiConnecting = true) ==
            AvatarState.SPEAKING &&
        AvatarResolver.resolve(false, false, true, false,
            waking = true, wifiConnecting = true) ==
            AvatarState.WAITING)
    check("waking over working",
        AvatarResolver.resolve(false, false, false, false,
            waking = true, wifiConnecting = true) ==
            AvatarState.WAKING)
    check("label hidden idle", AvatarState.IDLE.labelJa == null)
    check("labels ja",
        AvatarState.RECORDING.labelJa == "録音中" &&
        AvatarState.WAITING.labelJa == "考え中" &&
        AvatarState.SPEAKING.labelJa == "読み上げ中" &&
        AvatarState.WORKING.labelJa == "接続中…")
    check("waking/working mild bob",
        AvatarMotion.bobDp(AvatarState.WAKING, 550) != 0f &&
        AvatarMotion.bobDp(AvatarState.WORKING, 550) != 0f)
    check("waking/working normal zoom",
        AvatarZoom.targetScale(AvatarState.WAKING) == 1.0f &&
        AvatarZoom.targetScale(AvatarState.WORKING) == 1.0f)

    // 0.14.0: per-state looping video; screensaver still.
    check("video assets",
        AvatarState.IDLE.videoAsset == "avatar/idle.mp4" &&
        AvatarState.RECORDING.videoAsset == "avatar/recording.mp4" &&
        AvatarState.WAITING.videoAsset == "avatar/thinking.mp4" &&
        AvatarState.SPEAKING.videoAsset == "avatar/speaking.mp4" &&
        AvatarState.DARK.videoAsset == "avatar/disconnected.mp4" &&
        AvatarState.WAKING.videoAsset == "avatar/waking.mp4" &&
        AvatarState.WORKING.videoAsset == "avatar/connecting.mp4" &&
        AvatarState.PAIRING.videoAsset == "avatar/pairing.mp4" &&
        AvatarState.TOUCH.videoAsset == "avatar/touch.mp4")
    check("screensaver no video",
        AvatarState.SCREENSAVER.videoAsset == null)
    check("video assets distinct",
        AvatarState.values().mapNotNull { it.videoAsset }
            .toSet().size == 10)
    check("every video state has poster fallback",
        AvatarState.values().filter { it.videoAsset != null }
            .all { it.asset.endsWith(".png") })

    // 0.14.3: touch reaction only from idle, expires back.
    check("touch can from idle/touch only",
        TouchPolicy.canTouch(AvatarState.IDLE) &&
        TouchPolicy.canTouch(AvatarState.TOUCH) &&
        !TouchPolicy.canTouch(AvatarState.RECORDING) &&
        !TouchPolicy.canTouch(AvatarState.DARK) &&
        !TouchPolicy.canTouch(AvatarState.WAITING))
    check("touch effective while unexpired",
        TouchPolicy.effectiveState(AvatarState.IDLE, 100L, 4100L) ==
            AvatarState.TOUCH)
    check("touch expires to idle",
        TouchPolicy.effectiveState(AvatarState.IDLE, 4100L, 4100L) ==
            AvatarState.IDLE)
    check("touch never overrides busy states",
        TouchPolicy.effectiveState(AvatarState.RECORDING, 100L, 4100L) ==
            AvatarState.RECORDING &&
        TouchPolicy.effectiveState(AvatarState.DARK, 100L, 4100L) ==
            AvatarState.DARK)
    check("touch label hidden", AvatarState.TOUCH.labelJa == null)

    // 0.18.19: upside-down spike one-shot state.
    check("upside-down video asset",
        AvatarState.UPSIDE_DOWN.videoAsset ==
            "avatar/upside-down.mp4")
    check("upside-down is one-shot, others loop",
        !AvatarState.UPSIDE_DOWN.loops &&
        AvatarState.values().filter { it != AvatarState.UPSIDE_DOWN }
            .all { it.loops })
    check("upside-down label hidden",
        AvatarState.UPSIDE_DOWN.labelJa == null)
    check("touch cannot interrupt upside-down",
        !TouchPolicy.canTouch(AvatarState.UPSIDE_DOWN))

    // 0.18.21: upside-down policy (record 82).
    val up = UpsideDownPolicy()
    check("upside classify portrait", up.classify(0) == false && up.classify(30) == false && up.classify(330) == false)
    check("upside classify reverse", up.classify(180) == true && up.classify(150) == true && up.classify(210) == true)
    check("upside classify sideways/flat null", up.classify(90) == null && up.classify(270) == null && up.classify(-1) == null)
    check("upside no fire aligned", !up.onOrientation(0, 0L, false, true))
    check("upside candidate starts", !up.onOrientation(180, 100L, false, true))
    check("upside hold not yet", !up.onOrientation(180, 699L, false, true))
    check("upside fires after hold", up.onOrientation(180, 700L, false, true))
    check("upside no refire while playing", !up.onOrientation(0, 5000L, false, true))
    check("upside finish rotates to physical", up.finish(180, 5000L, false))
    check("upside cooldown blocks", !up.onOrientation(0, 5500L, true, true) && !up.onOrientation(0, 6100L, true, true))
    check("upside fires back after cooldown+hold", up.onOrientation(0, 6700L, true, true))
    check("upside finish returned keeps current", up.finish(180, 9000L, true))
    check("upside gated resets candidate", !up.onOrientation(0, 11000L, true, false) && !up.onOrientation(0, 12000L, true, true) && !up.onOrientation(0, 12500L, true, true))
    check("upside sideways resets candidate", !up.onOrientation(90, 12600L, true, true) && !up.onOrientation(0, 12700L, true, true) && !up.onOrientation(0, 13200L, true, true))
    check("upside fires again", up.onOrientation(0, 13300L, true, true))
    up.cancel(14000L)
    check("upside cancel cooldown", !up.onOrientation(180, 14500L, false, true))
    check("upside finish flat keeps current", UpsideDownPolicy().finish(-1, 0L, true))

    // 0.19.3: server activity label (record 93).
    // 0.19.4: idle/online show no label (record 94).
    check("activity online/idle no label", ActivityLabel.labelFor("online", "online") == null && ActivityLabel.labelFor("idle", null) == null && ActivityLabel.labelFor("idle", "待機中") == null)
    check("activity known codes", ActivityLabel.labelFor("working", null) == "作業中" && ActivityLabel.labelFor("responding", null) == "返信中" && ActivityLabel.labelFor("making_something", null) == "作成中" && ActivityLabel.labelFor("waiting_for_subagents", null) == "サブエージェント待ち" && ActivityLabel.labelFor("needs_approval", null) == "承認待ち" && ActivityLabel.labelFor("out_of_credits", null) == "クレジット不足")
    check("activity server text wins", ActivityLabel.labelFor("working", "天気を調べています") == "天気を調べています")
    check("activity unknown busy", ActivityLabel.labelFor("brand_new", null) == "作業中")
    check("activity empty null", ActivityLabel.labelFor(null, "x") == null && ActivityLabel.labelFor("", null) == null)
    check("activity text sanitized", ActivityLabel.labelFor("working", " a\n b ") == "a b")

    // 0.20.14: avatar video double-buffer race guard
    // (record 117). Short press: recording prepares while
    // idle is showing, state flips back to idle before
    // the prepare lands; the pending recording clip must
    // be cancelled and must never swap in.
    check("video cancel pending on flip back",
        AvatarVideoPolicy.shouldCancelPending(
            "avatar/idle.mp4", "avatar/recording.mp4"))
    check("video keep pending while desired",
        !AvatarVideoPolicy.shouldCancelPending(
            "avatar/recording.mp4", "avatar/recording.mp4"))
    check("video no pending nothing to cancel",
        !AvatarVideoPolicy.shouldCancelPending(
            "avatar/idle.mp4", null))
    check("video cancel pending when desired null",
        AvatarVideoPolicy.shouldCancelPending(
            null, "avatar/recording.mp4"))
    check("video stale prepare after flip back",
        AvatarVideoPolicy.isStalePrepare(
            "avatar/recording.mp4", "avatar/idle.mp4") &&
        !AvatarVideoPolicy.isStalePrepare(
            "avatar/idle.mp4", "avatar/idle.mp4"))
    check("video swap ok current generation desired",
        AvatarVideoPolicy.canSwap(
            3, 3, 1, 1, true,
            "avatar/recording.mp4", "avatar/recording.mp4"))
    check("video swap blocked stale generation",
        !AvatarVideoPolicy.canSwap(
            2, 3, 1, 1, true,
            "avatar/recording.mp4", "avatar/recording.mp4"))
    check("video swap blocked desired moved on",
        !AvatarVideoPolicy.canSwap(
            3, 3, 1, 1, true,
            "avatar/recording.mp4", "avatar/idle.mp4"))
    check("video swap blocked wrong slot or unprepared",
        !AvatarVideoPolicy.canSwap(
            3, 3, 0, 1, true,
            "avatar/idle.mp4", "avatar/idle.mp4") &&
        !AvatarVideoPolicy.canSwap(
            3, 3, 1, 1, false,
            "avatar/idle.mp4", "avatar/idle.mp4") &&
        !AvatarVideoPolicy.canSwap(
            3, 3, 1, 1, true, null, "avatar/idle.mp4"))

    println("avatar: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

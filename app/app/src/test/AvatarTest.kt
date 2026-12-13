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
    check("assets", AvatarState.IDLE.asset == "goma_idle.png" &&
        AvatarState.RECORDING.asset == "goma_waking.png" &&
        AvatarState.WAITING.asset == "goma_base.png" &&
        AvatarState.SPEAKING.asset == "goma_base.png" &&
        AvatarState.DARK.asset == "goma_dark.png")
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
    check("variant assets", AvatarMotion.IDLE_VARIANT_ASSETS == listOf(
        "goma_working.png", "goma_making.png", "goma_milestone.png"))
    check("variant index range",
        (0..10).all { AvatarMotion.variantIndex(it / 10f, -1) in 0..2 })
    check("variant no repeat",
        (0..20).all { AvatarMotion.variantIndex(it / 20f, 1) != 1 })

    println("avatar: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

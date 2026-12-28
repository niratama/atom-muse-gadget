package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // Defaults: badge channel, badge LED green,
    // 1000/2000, not ongoing.
    val d = LedCommand.parseRequest(mapOf("on" to true))
    check("defaults parsed", d != null)
    check("default channel", d?.channel == "badge")
    check(
        "default colour is badge LED green",
        d?.colorArgb == LedCommand.BADGE_COLOR_ARGB
    )
    // Badge LED shape (0.20.44, record 149): fresh
    // DEFAULT-importance channel, non-ongoing, green
    // -- the shape that actually blinked screen-off.
    check(
        "badge channel migrated",
        LedCommand.BADGE_CHANNEL_ID == "chat_badge_led" &&
            LedCommand.OLD_BADGE_CHANNEL_ID ==
                "chat_badge_blue"
    )
    check(
        "badge importance default",
        LedCommand.BADGE_IMPORTANCE == 3
    )
    check(
        "badge not ongoing",
        !LedCommand.BADGE_ONGOING
    )
    check(
        "badge colour green",
        LedCommand.BADGE_COLOR_ARGB ==
            0xFF00FF00.toInt()
    )
    check("default on_ms", d?.onMs == 1000)
    check("default off_ms", d?.offMs == 2000)
    check("default not ongoing", d?.ongoing == false)

    // Off still parses (colour etc. optional).
    check(
        "off parses",
        LedCommand.parseRequest(
            mapOf("on" to false)
        )?.on == false
    )

    // Full params, JSON numbers as Double/Long.
    val f = LedCommand.parseRequest(
        mapOf(
            "on" to true, "color" to "red",
            "on_ms" to 500.0, "off_ms" to 0L,
            "channel" to "test", "ongoing" to true
        )
    )
    check("full parsed", f != null)
    check("red", f?.colorArgb == 0xFFFF0000.toInt())
    check("on_ms 500", f?.onMs == 500)
    check("off_ms 0 steady", f?.offMs == 0)
    check("test channel", f?.channel == "test")
    check("ongoing", f?.ongoing == true)
    check(
        "test channel id per colour",
        f != null &&
            LedCommand.testChannelId(f) == "led_test_red"
    )

    // Hex colour, case-insensitive.
    val h = LedCommand.parseRequest(
        mapOf("on" to true, "color" to "#00FF80")
    )
    check(
        "hex colour",
        h?.colorArgb == 0xFF00FF80.toInt()
    )
    check(
        "hex channel id",
        h != null &&
            LedCommand.testChannelId(h) == "led_test_00ff80"
    )
    check(
        "colour hex round-trip",
        h != null &&
            LedCommand.colorHex(h.colorArgb) == "#00FF80"
    )

    // Invalid requests reject whole invoke.
    check(
        "missing on",
        LedCommand.parseRequest(emptyMap()) == null
    )
    check(
        "on not bool",
        LedCommand.parseRequest(
            mapOf("on" to "true")
        ) == null
    )
    check(
        "unknown colour",
        LedCommand.parseRequest(
            mapOf("on" to true, "color" to "pink")
        ) == null
    )
    check(
        "short hex",
        LedCommand.parseRequest(
            mapOf("on" to true, "color" to "#FFF")
        ) == null
    )
    check(
        "on_ms too small",
        LedCommand.parseRequest(
            mapOf("on" to true, "on_ms" to 50)
        ) == null
    )
    check(
        "on_ms zero rejected",
        LedCommand.parseRequest(
            mapOf("on" to true, "on_ms" to 0)
        ) == null
    )
    check(
        "off_ms too large",
        LedCommand.parseRequest(
            mapOf("on" to true, "off_ms" to 10001)
        ) == null
    )
    check(
        "fractional ms",
        LedCommand.parseRequest(
            mapOf("on" to true, "on_ms" to 500.5)
        ) == null
    )
    check(
        "unknown channel",
        LedCommand.parseRequest(
            mapOf("on" to true, "channel" to "other")
        ) == null
    )
    check(
        "ongoing not bool",
        LedCommand.parseRequest(
            mapOf("on" to true, "ongoing" to 1)
        ) == null
    )

    // Spec shape.
    val spec = LedCommand.spec()
    check("spec description", spec["description"] is String)
    @Suppress("UNCHECKED_CAST")
    val required = spec["required"] as Map<String, Any?>
    check("spec requires on", required.containsKey("on"))
    @Suppress("UNCHECKED_CAST")
    val optional = spec["optional"] as Map<String, Any?>
    check(
        "spec optional keys",
        optional.keys == setOf(
            "color", "on_ms", "off_ms", "channel",
            "ongoing"
        )
    )

    // Log line carries settings only.
    val log = d?.let { LedCommand.logLine(it) } ?: ""
    check("log on", log.contains("device.led on"))
    check("log channel", log.contains("channel=badge"))
    check("log colour", log.contains("#00FF00"))

    println("led checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

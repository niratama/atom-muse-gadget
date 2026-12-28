package jp.poi.atomgadget

/**
 * device.led invoke (0.20.41, record 147): light or
 * clear the notification LED on demand, mainly to
 * check whether the new-activity (badge) LED path
 * works at all. The owner reported the badge LED
 * seemed not to light (2026-12-27), so this command
 * reuses the badge LED's own channel by default and
 * can vary the suspects one at a time: channel
 * (badge = the badge channel below, test = a fresh
 * default-importance
 * channel per colour), ongoing (the badge
 * notification is ongoing; some devices do not light
 * the LED for ongoing notifications), colour and
 * blink pattern. The response reports the channel's
 * actual importance / lights setting / light colour
 * read back from the system, so a channel the owner
 * (or the system) switched lights off on is visible
 * in the result instead of guesswork.
 *
 * Pure JVM: params parsing, colour names, spec and
 * log line are unit-tested (test-led.sh); the
 * runtime owns the NotificationManager work. The
 * test notification has its own id, so switching it
 * off never cancels the badge notification.
 */
object LedCommand {
    const val COMMAND = "device.led"

    // Badge LED notification shape (0.20.44, record
    // 149 follow-up): the old chat_badge_blue channel
    // (IMPORTANCE_LOW, ongoing, blue) never lit the
    // LED even screen-off, while the test channel
    // (IMPORTANCE_DEFAULT, non-ongoing) blinked red
    // screen-off. Importance and/or ongoing was the
    // blocker, so the badge notification now mirrors
    // the shape that lit: fresh channel (importance
    // is fixed at creation), DEFAULT importance but
    // silent (no sound/vibration on the channel; the
    // badge alert sound/vibrate stays separate), and
    // non-ongoing. Colour: measured 2026-12-28, the
    // Atom LED renders blue/amber/purple/white as
    // red and green as green (red/green hardware),
    // so blue would blink red anyway and clash with
    // the charging LED; green is the one distinct
    // colour, so the badge LED is green while the
    // on-screen dot stays blue.
    const val BADGE_CHANNEL_ID = "chat_badge_led"
    const val OLD_BADGE_CHANNEL_ID = "chat_badge_blue"
    const val BADGE_IMPORTANCE = 3 // IMPORTANCE_DEFAULT
    const val BADGE_ONGOING = false
    const val BADGE_COLOR_ARGB = 0xFF00FF00.toInt()

    const val CHANNEL_BADGE = "badge"
    const val CHANNEL_TEST = "test"

    const val DEFAULT_ON_MS = 1000
    const val DEFAULT_OFF_MS = 2000
    const val MIN_MS = 100
    const val MAX_MS = 10_000

    /**
     * Named colours; blue is the badge dot blue
     * (ChatBadges.COLOR_ARGB, kept as a literal so
     * this file stays dependency-free for its test).
     */
    val NAMED_COLORS: Map<String, Int> = linkedMapOf(
        "blue" to 0xFF1D9BF0.toInt(),
        "red" to 0xFFFF0000.toInt(),
        "green" to 0xFF00FF00.toInt(),
        "amber" to 0xFFFFBF00.toInt(),
        "purple" to 0xFFBF00FF.toInt(),
        "white" to 0xFFFFFFFF.toInt()
    )

    data class Request(
        val on: Boolean,
        val colorArgb: Int,
        val colorName: String,
        val onMs: Int,
        val offMs: Int,
        val channel: String,
        val ongoing: Boolean
    )

    /**
     * Params: on (required bool). Optional: color
     * (name or "#RRGGBB", default green, the badge
     * LED colour), on_ms /
     * off_ms (blink pattern, defaults 1000/2000,
     * off_ms 0 asks for steady), channel
     * ("badge" default, or "test"), ongoing (bool,
     * default false). Strict: unknown colour/channel
     * or out-of-range timing rejects the invoke.
     * Null = invalid request.
     */
    fun parseRequest(params: Map<String, Any?>): Request? {
        val on = params["on"] as? Boolean ?: return null
        val colorRaw = when (val v = params["color"]) {
            null -> "green"
            is String -> v.trim().lowercase()
            else -> return null
        }
        val colorArgb = parseColor(colorRaw) ?: return null
        val onMs = parseMs(params["on_ms"], DEFAULT_ON_MS)
            ?: return null
        val offMs = parseMs(
            params["off_ms"], DEFAULT_OFF_MS, allowZero = true
        ) ?: return null
        val channel = when (val v = params["channel"]) {
            null -> CHANNEL_BADGE
            is String -> v.trim().lowercase()
            else -> return null
        }
        if (channel != CHANNEL_BADGE &&
            channel != CHANNEL_TEST
        ) return null
        val ongoing = when (val v = params["ongoing"]) {
            null -> false
            is Boolean -> v
            else -> return null
        }
        return Request(
            on, colorArgb, colorRaw, onMs, offMs,
            channel, ongoing
        )
    }

    /** Named colour or "#RRGGBB" to opaque ARGB. */
    fun parseColor(raw: String): Int? {
        NAMED_COLORS[raw]?.let { return it }
        if (!raw.startsWith("#") || raw.length != 7) {
            return null
        }
        val rgb = raw.substring(1).toIntOrNull(16)
            ?: return null
        return (0xFF shl 24) or rgb
    }

    private fun parseMs(
        value: Any?, default: Int, allowZero: Boolean = false
    ): Int? {
        if (value == null) return default
        val n = (value as? Number)?.toDouble() ?: return null
        if (n != n.toInt().toDouble()) return null
        val ms = n.toInt()
        if (allowZero && ms == 0) return 0
        return if (ms in MIN_MS..MAX_MS) ms else null
    }

    /**
     * Test-channel id per colour: a channel's light
     * colour is fixed at creation (later updates only
     * rename it), so each colour needs its own
     * channel for the colour to take effect.
     */
    fun testChannelId(request: Request): String =
        "led_test_" + request.colorName
            .removePrefix("#")

    /** "#RRGGBB" for responses and logs. */
    fun colorHex(argb: Int): String =
        "#%06X".format(argb and 0xFFFFFF)

    /** Log line: settings only, nothing private. */
    fun logLine(request: Request): String =
        "mg: device.led " +
            (if (request.on) "on" else "off") +
            " channel=${request.channel}" +
            " color=${colorHex(request.colorArgb)}" +
            " onMs=${request.onMs} offMs=${request.offMs}" +
            " ongoing=${request.ongoing}"

    /** commands_v2 declaration for device.led. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Light or clear the notification LED " +
            "(test/diagnostic for the new-activity " +
            "badge LED). By default it uses the badge " +
            "LED's own channel; channel=test uses a " +
            "fresh default-importance channel. The " +
            "result reports the channel's actual " +
            "importance and lights setting. Switching " +
            "off cancels only this test notification, " +
            "not the badge one.",
        "required" to linkedMapOf(
            "on" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "True lights the LED, false clears it"
            )
        ),
        "optional" to linkedMapOf(
            "color" to linkedMapOf(
                "type" to "string",
                "description" to
                    "green (default), blue, red, amber, " +
                    "purple, white, or #RRGGBB. On the " +
                    "badge channel the channel's own " +
                    "green wins on Android 8+."
            ),
            "on_ms" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "Blink on time, 100-10000 (default 1000)"
            ),
            "off_ms" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "Blink off time, 0-10000 " +
                    "(default 2000; 0 asks for steady)"
            ),
            "channel" to linkedMapOf(
                "type" to "string",
                "description" to
                    "badge (default, same channel as " +
                    "the new-activity LED) or test " +
                    "(fresh default-importance channel)"
            ),
            "ongoing" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "Post as an ongoing notification " +
                    "(default false; ongoing may " +
                    "suppress the LED on this device)"
            )
        ),
        "timeout_ms" to 5000
    )
}

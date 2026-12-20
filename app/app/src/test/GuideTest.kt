package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // protocols/DEVICE.md limits: 1..4096 bytes of UTF-8 Markdown,
    // one top-level heading on the first line.
    check("guide non-empty", DeviceGuide.guideBytes() > 0)
    check("guide within 4096 bytes",
        DeviceGuide.guideBytes() <= DeviceGuide.MAX_BYTES)
    check("guide starts with heading",
        DeviceGuide.GUIDE.startsWith("# "))
    check("guide single top-level heading",
        DeviceGuide.GUIDE.lines().count { it.startsWith("# ") } == 1)
    check("guide no code fences", !DeviceGuide.GUIDE.contains("```"))
    check("guide no html", !DeviceGuide.GUIDE.contains("<"))

    // Payload shape: {"format": "markdown", "guide": ...}
    val payload = DeviceGuide.payload()
    check("payload format", payload["format"] == "markdown")
    check("payload guide", payload["guide"] == DeviceGuide.GUIDE)
    check("payload keys", payload.keys == setOf("format", "guide"))

    // commands_v2 spec: no parameters.
    val spec = DeviceGuide.spec()
    check("command name", DeviceGuide.COMMAND == "device.guide")
    check("spec description",
        (spec["description"] as? String)?.isNotEmpty() == true)
    check("spec required empty",
        (spec["required"] as? Map<*, *>)?.isEmpty() == true)
    check("spec optional empty",
        (spec["optional"] as? Map<*, *>)?.isEmpty() == true)

    // Content the guide must carry (0.15.5): the capabilities and
    // the video rotation-flag rule in particular.
    val g = DeviceGuide.GUIDE
    check("mentions voice memos", g.contains("Voice memos"))
    check("mentions photo image only", g.contains("image only"))
    check("mentions video 10 seconds", g.contains("10 seconds"))
    check("mentions silent mp4", g.contains("silent MP4"))
    check("mentions rotation flag", g.contains("rotation metadata flag"))
    check("mentions pixels not rotated", g.contains("pixels are NOT rotated"))
    check("mentions media sandbox link",
        g.contains("sandbox://workspace/") &&
            g.contains("tappable chip"))
    check("mentions side chat", g.contains("side chat"))
    check("mentions tts", g.contains("text-to-speech"))
    check("mentions send queue", g.contains("Send queue"))
    check("mentions device.location", g.contains("device.location"))
    check("mentions location age", g.contains("age_s"))
    check("mentions reon.tag.read", g.contains("reon.tag.read"))
    check("mentions geofence.set", g.contains("geofence.set"))
    check("no stale no-location claim",
        !g.contains("no location command"))

    println("guide checks=$checks failures=$failures " +
        "bytes=${DeviceGuide.guideBytes()}")
    if (failures > 0) kotlin.system.exitProcess(1)
}

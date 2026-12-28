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

    // Content the guide must carry (0.20.35 summary):
    // essentials, the setup pointer, the help topics and
    // the video rotation-flag rule in particular.
    val g = DeviceGuide.GUIDE
    check("mentions voice memos", g.contains("Voice memos"))
    check("mentions photo image only", g.contains("image only"))
    check("mentions video 10 seconds", g.contains("10 s"))
    check("mentions silent mp4", g.contains("silent MP4"))
    check("mentions rotation flag",
        g.contains("rotation metadata flag"))
    check("mentions pixels not rotated",
        g.contains("pixels NOT rotated"))
    check("mentions media sandbox link",
        g.contains("sandbox://workspace/") &&
            g.contains("tappable"))
    check("mentions tts", g.contains("text-to-speech"))
    check("mentions send queue", g.contains("queue"))
    check("mentions device.help", g.contains("device.help"))
    check("mentions marker setup",
        g.contains("marker_chat_id") && g.contains("setup"))
    check("mentions display.chats", g.contains("display.chats"))
    check("mentions display.map", g.contains("display.map"))
    check("mentions device.led", g.contains("device.led"))
    check("no json list reply instruction",
        !g.contains("JSON array only"))
    check("no stale no-location claim",
        !g.contains("no location command"))

    // device.help (0.20.35): one topic per call, each
    // section capped, unknown topic returns the index.
    check("help command name",
        DeviceGuide.HELP_COMMAND == "device.help")
    val helpSpec = DeviceGuide.helpSpec()
    check("help spec optional topic",
        (helpSpec["optional"] as? Map<*, *>)
            ?.containsKey("topic") == true)
    for (topic in DeviceGuide.TOPICS) {
        val hp = DeviceGuide.helpPayload(topic)
        check("help $topic shape",
            hp["format"] == "markdown" &&
                hp["topic"] == topic &&
                (hp["help"] as? String)?.startsWith("# ") == true)
        check("help $topic within cap",
            DeviceGuide.helpBytes(topic) in
                1..DeviceGuide.HELP_MAX_BYTES)
    }
    val index = DeviceGuide.helpPayload(null)
    check("help index lists topics",
        index["topics"] == DeviceGuide.TOPICS &&
            DeviceGuide.TOPICS.all {
                (index["help"] as String).contains(it)
            })
    check("help unknown topic returns index",
        DeviceGuide.helpPayload("nope")["topics"] ==
            DeviceGuide.TOPICS)
    check("help topic case/space tolerant",
        DeviceGuide.helpPayload(" Setup ")["topic"] == "setup")
    val setup = DeviceGuide.helpPayload("setup")["help"] as String
    check("setup explains marker chat",
        setup.contains("marker_chat_id") &&
            setup.contains("dedicated side chat") &&
            setup.contains("display.chats"))
    val chats = DeviceGuide.helpPayload("chats")["help"] as String
    check("chats explains hourly marker",
        chats.contains("marker") && chats.contains("badge"))
    check("chats explains device.led",
        chats.contains("device.led"))
    val alarms = DeviceGuide.helpPayload("alarms")["help"] as String
    check("alarms explains device ringing",
        alarms.contains("alarm.set") &&
            alarms.contains("offline"))
    val map = DeviceGuide.helpPayload("map")["help"] as String
    check("map explains display.map",
        map.contains("display.map") &&
            map.contains("latitude") &&
            map.contains("OpenStreetMap"))

    println("guide checks=$checks failures=$failures " +
        "bytes=${DeviceGuide.guideBytes()} " +
        "helpMax=" + DeviceGuide.TOPICS.maxOf {
            DeviceGuide.helpBytes(it)
        })
    if (failures > 0) kotlin.system.exitProcess(1)
}

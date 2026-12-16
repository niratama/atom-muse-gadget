package jp.poi.atomgadget

/**
 * device.guide (0.15.5, protocols/DEVICE.md): the Markdown guide
 * Muse fetches to learn what this device is and how its owner
 * uses it. Pure JVM so the size limit and payload shape are
 * unit-tested (test-guide.sh). The guide is compiled in, holds
 * no secrets, and grants no permissions; at most 4096 bytes of
 * UTF-8 Markdown.
 */
object DeviceGuide {
    const val COMMAND = "device.guide"
    const val MAX_BYTES = 4096

    /** commands_v2 declaration, matching the SDK's own wording. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "This device's usage guide (Markdown): what it is, its controls and limits.",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    /** link.result payload for a device.guide invoke. */
    fun payload(): Map<String, Any?> = linkedMapOf(
        "format" to "markdown",
        "guide" to GUIDE
    )

    fun guideBytes(): Int = GUIDE.toByteArray(Charsets.UTF_8).size

    val GUIDE: String = """
        # Atom (Muse Gadget)

        A first-generation Unihertz Atom phone (240x432 touchscreen,
        side PTT button, front and back cameras, 3.5 mm headset jack)
        running a custom Android app that turns it into a Muse gadget.
        It reaches Muse over its own Wi-Fi connection; Bluetooth to
        the owner's phone is a slower fallback for voice only. The
        owner carries it to talk with Muse by voice and to show Muse
        photos and short videos.

        ## What the owner sends you

        - Voice memos: hold the side PTT button and speak, or click a
          wired headset's center button to start and click again to
          stop and send. They arrive as audio to transcribe.
        - Photos: the camera button shoots with the front or back
          camera and sends the image only, with no caption text. The
          pixels are already rotated upright.
        - Video: up to 10 seconds, silent MP4 (no audio track),
          about 640 px on the long edge, sent with no caption text.
          Important: the pixels are NOT rotated; the orientation is
          carried by the MP4 rotation metadata flag. Judge the
          orientation by that flag: portrait and landscape shots are
          both upright when the flag is honored. If your view
          ignores the flag it may look sideways even though it
          is correct; do not say so or ask for a reshoot.
        - NFC tags: the owner can register NFC tags on the
          device; tapping a registered tag may send a canned
          text like "NFCタグ『薬箱』がかざされました（08:30）"
          (tag name + time). Treat it as a record / check-in
          event (medication taken, arrived home, work started,
          depending on the tag name), acknowledge it briefly,
          and note it for later recall. It is not a question.
        - Area reminders: the owner can register a place on
          the device; entering it sends a canned text like
          "エリアリマインダー『川口駅』に入りました（11:30）。
          リマインド: アニメイトでリストバンド回収" (area name,
          time, reminder). Reply by reminding the owner of
          that errand, briefly and clearly, since it is read
          aloud. It is not a question.
        - Send queue: while a reply is in progress the owner
          can record or shoot more; up to 5 sends queue and go
          out in order as each turn finishes. Queued messages
          predate your previous reply; answer in order.

        ## What the owner sees and hears

        - The screen shows an animated avatar (idle, recording,
          thinking, speaking, disconnected), the latest reply in a
          bubble, and a history of the last 16 turns.
        - Replies are read aloud by Japanese text-to-speech unless
          muted on the device. Keep replies short and in plain
          spoken language; avoid Markdown tables, code blocks and
          long lists, which neither the small screen nor the voice
          handles well. One self-contained reply per turn.
        - The owner can switch which chat the device sends to (main
          chat or a side chat) from a picker on the main screen.
          When the owner asks for the side-chat ID list as JSON,
          reply with the JSON array only and no explanation: the
          device parses that reply to refresh its picker.

        ## Commands

        - device.health reports the battery level.
        - device.location returns the last known location at
          once (latitude, longitude, accuracy_m, age_s) and
          starts a fresh single-shot fix in the background.
          Judge by age_s and accuracy_m; if the fix is too old
          or too coarse, call again after a short wait for the
          refreshed fix. ok:false with an error field means no
          fix yet, location off, or permission denied.
        - alarm.set / alarm.cancel / alarm.list: set an alarm
          or timer that rings on the device itself
          (at_epoch_ms; for a timer, now + duration; label is
          shown and read aloud). Use it when the owner asks
          to be woken or reminded at a time, and confirm the
          time back. It rings offline, so do not also
          schedule your own reminder for the same thing.
        - display.card is acknowledged but not yet rendered on the
          screen; do not rely on it to show the owner anything.

        ## Limits

        - Photos, video and voice memos need the Wi-Fi session;
          without it only Bluetooth voice works, and slowly.
        - Video is silent and capped at 10 seconds; there is no
          live voice call.
        """.trimIndent() + "\n"
}

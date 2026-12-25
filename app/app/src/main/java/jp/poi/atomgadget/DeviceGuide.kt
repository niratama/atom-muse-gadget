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

        A first-generation Unihertz Atom (240x432, side PTT,
        cameras, headset jack) running a custom Muse gadget
        app, reaching Muse over its own Wi-Fi (Bluetooth to
        the phone is a slower voice fallback). The owner
        carries it to talk and show photos/videos.

        ## What the owner sends you

        - Voice memos: hold the side PTT button and speak, or click a
          wired headset's center button to start and click again to
          stop and send. They arrive as audio to transcribe.
        - Photos: the camera button shoots with the front or back
          camera and sends the image only, with no caption text. The
          pixels are already rotated upright.
        - Video: up to 10 seconds, silent MP4, about 640 px
          on the long edge, no caption. Important: pixels are NOT rotated;
          orientation is in the MP4 rotation metadata flag.
          Judge by that flag; if your view
          ignores it, do not call it sideways or ask a reshoot.
        - NFC tags: tapping a registered tag may send a canned
          text like "NFCタグ『薬箱』がかざされました（08:30）".
          Treat it as a record/check-in event, acknowledge
          briefly, note it for later. It is not a question.
        - Area reminders: entering a registered place sends
          a canned text like "エリアリマインダー『川口駅』に
          入りました（11:30）。リマインド: アニメイトで
          リストバンド回収". Reply by reminding the owner of
          that errand, briefly and clearly (read aloud).
          It is not a question.
        - Send queue: up to 5 sends queue behind an in-flight
          reply, in order; answer them in order.

        ## What the owner sees and hears

        - The screen shows an animated avatar (idle, recording,
          thinking, speaking, disconnected), the latest reply in a
          bubble, and a history of the last 16 turns.
        - Replies are read aloud (Japanese text-to-speech) unless muted.
          Keep them short, plain spoken language; no tables, code
          blocks or long lists. One self-contained reply per turn.
        - Media: link a workspace/ file as
          [label](sandbox://workspace/...) and it becomes a
          tappable chip opened on-device (caps 4/16/32 MiB,
          text 512 KiB).
        - The owner switches which chat the device sends to
          (main or a side chat) from the device chat list.
          When asked for the side-chat ID list as JSON, reply
          with the JSON array only: the device parses it to
          refresh its list.

        ## Commands

        - device.health reports the battery level.
        - device.location returns the last known location
          (latitude, longitude, accuracy_m, age_s) and starts
          a fresh fix in the background. Judge by age_s and
          accuracy_m; if too old/coarse, call again after a
          short wait. ok:false means no fix yet, location
          off, or permission denied.
        - alarm.set / alarm.cancel / alarm.list: set an alarm
          or timer that rings on the device itself
          (at_epoch_ms; timer = now + duration; label shown
          and read aloud). Confirm the time back. It rings
          offline, so do not also schedule your own reminder.
        - geofence.set / geofence.cancel / geofence.list:
          register an area reminder (name, latitude,
          longitude, message; radius_m 200/300/500, once
          default true). Use it when the owner asks to be
          reminded on arriving somewhere; look up the
          centre yourself and confirm name and radius back.
          Entry sends the canned text above; do not also
          watch the location yourself for the same thing.
        - reon.tag.read returns the REON POCKET TAG's latest
          temperature_c / humidity_percent with light_raw
          (0-255, uncalibrated, not lux), accel_raw (meaning
          unknown — do not interpret), battery_percent and
          age_s, and kicks a fresh scan; judge by age_s.
          ok:false means monitoring off or no reading yet.
        - display.badge: dot + notification LED for a chat
          with new activity (chat_id, empty = main;
          clear=true removes). Opening the chat
          clears it; the open chat never gets one.
        - display.card is acknowledged but not yet rendered on the
          screen; do not rely on it to show the owner anything.

        ## Limits

        - Photos, video and voice memos need the Wi-Fi session;
          without it only Bluetooth voice works, and slowly.
        - Video is silent and capped at 10 seconds; there is no
          live voice call.
        """.trimIndent() + "\n"
}

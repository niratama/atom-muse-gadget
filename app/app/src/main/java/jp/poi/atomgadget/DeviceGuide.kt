package jp.poi.atomgadget

/**
 * device.guide (0.15.5, protocols/DEVICE.md): the Markdown guide
 * Muse fetches to learn what this device is and how its owner
 * uses it. Pure JVM so the size limit and payload shape are
 * unit-tested (test-guide.sh). The guide is compiled in, holds
 * no secrets, and grants no permissions; at most 4096 bytes of
 * UTF-8 Markdown.
 *
 * Since 0.20.35 (record 138) the guide itself is the summary:
 * what the device is, the rules that must not be missed, and a
 * one-line command list. Detail lives behind device.help,
 * one topic per call, so neither response grows without bound
 * as commands are added. The setup topic carries the marker
 * chat initial setup (the dedicated side chat id is no longer
 * compiled in; Muse sends it once via display.chats).
 */
object DeviceGuide {
    const val COMMAND = "device.guide"
    const val HELP_COMMAND = "device.help"
    const val MAX_BYTES = 4096

    /** Per-topic help cap, well under the guide limit. */
    const val HELP_MAX_BYTES = 2048

    /** commands_v2 declaration, matching the SDK's own wording. */
    fun spec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "This device's usage guide (Markdown): what it is, its controls and limits.",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    /** commands_v2 declaration for device.help. */
    fun helpSpec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Detailed help for one topic of this device's " +
            "guide (Markdown). Call device.guide first; " +
            "then fetch the topic you need. Without a " +
            "topic, returns the topic list.",
        "required" to emptyMap<String, Any?>(),
        "optional" to linkedMapOf(
            "topic" to linkedMapOf(
                "type" to "string",
                "description" to
                    "One of: " + TOPICS.joinToString(", ")
            )
        ),
        "timeout_ms" to 5000
    )

    /** link.result payload for a device.guide invoke. */
    fun payload(): Map<String, Any?> = linkedMapOf(
        "format" to "markdown",
        "guide" to GUIDE
    )

    /**
     * link.result payload for a device.help invoke.
     * Unknown or missing topic returns the topic index
     * instead of an error, so a caller can recover.
     */
    fun helpPayload(topic: String?): Map<String, Any?> {
        val key = topic?.trim()?.lowercase()
        val text = if (key == null) null else SECTIONS[key]
        return if (text == null) {
            linkedMapOf(
                "format" to "markdown",
                "topics" to TOPICS,
                "help" to INDEX
            )
        } else {
            linkedMapOf(
                "format" to "markdown",
                "topic" to key,
                "help" to text
            )
        }
    }

    fun guideBytes(): Int = GUIDE.toByteArray(Charsets.UTF_8).size

    fun helpBytes(topic: String): Int =
        (SECTIONS[topic] ?: "").toByteArray(Charsets.UTF_8).size

    val TOPICS: List<String> = listOf(
        "setup", "sends", "replies", "chats",
        "location", "alarms", "reminders", "map", "limits"
    )

    private val INDEX: String = """
        # Atom help topics

        Call device.help with one topic:
        - setup: first-time setup (marker chat)
        - sends: voice memos, photos, video, NFC, queue
        - replies: how replies are shown and read aloud
        - chats: chat list, badges, display.chats
        - location: device.location
        - alarms: alarm.set / cancel / list
        - reminders: geofence area reminders, REON tag
        - map: display.map (show a place on the map)
        - limits: what the device cannot do
        """.trimIndent() + "\n"

    private val SECTIONS: Map<String, String> = linkedMapOf(
        "setup" to """
            # Setup: marker chat

            The chat list and new-activity badges use a
            dedicated side chat as machinery: the device
            sends list-refresh requests there, and your
            hourly check compares chat order against it.
            Its id is not built in; the device learns it
            from you once and stores it.

            First-time setup:
            1. Create a dedicated side chat for this
               gadget (any name, e.g. "Atom chat list").
               Keep it unarchived; do not use it for
               conversation.
            2. Call display.chats with chats=[all
               non-archived side chats in update order,
               excluding the marker chat] and
               marker_chat_id=<that chat's id>.
            3. From then on, include marker_chat_id in
               every display.chats call, and post a
               short marker message to that chat after
               each hourly check so its position stays
               the badge marker (see topic chats).

            If the device asks for a list refresh before
            setup, the request arrives in the current
            chat instead; do the setup above, then
            reply briefly. Re-sending marker_chat_id
            with a new id replaces the stored one.
            """.trimIndent() + "\n",
        "sends" to """
            # What the owner sends you

            - Voice memos: hold the side PTT and speak,
              or click a wired/BT headset button to
              start/stop and send. They arrive as audio
              to transcribe.
            - Photos: the camera button shoots with the
              front or back camera and sends the image
              only, with no caption text. The pixels
              are already rotated upright.
            - Video: up to 10 seconds, silent MP4, about
              640 px on the long edge, no caption.
              Important: pixels are NOT rotated;
              orientation is in the MP4 rotation
              metadata flag. Judge by that flag; if
              your view ignores it, do not call it
              sideways or ask a reshoot.
            - NFC tags: tapping a registered tag may
              send a canned text like
              "NFCタグ『薬箱』がかざされました（08:30）".
              A record/check-in event, not a question:
              acknowledge briefly and note it.
            - Area reminders: entering a registered
              place sends a canned text naming the
              place and the errand. Reply by reminding
              the owner of it, briefly and clearly
              (read aloud). Not a question.
            - Send queue: up to 5 sends queue behind a
              reply; answer them in order.
            """.trimIndent() + "\n",
        "replies" to """
            # What the owner sees and hears

            - The screen shows an animated avatar, the
              latest reply in a bubble, and the last
              16 turns.
            - Replies are read aloud (Japanese
              text-to-speech) unless muted or in silent
              (manner) mode without earphones, when
              they show only and the device vibrates.
              With earphones connected they are read
              aloud even in manner mode.
            - Keep replies short, plain spoken
              language; one self-contained reply per
              turn. The owner may be walking and only
              listening.
            - Media: link a workspace/ file as
              [label](sandbox://workspace/...) and it
              becomes a tappable chip opened
              on-device. Nothing downloads until the
              owner taps it.
            - The owner switches which chat the device
              sends to (main or a side chat) from the
              device chat list.
            """.trimIndent() + "\n",
        "chats" to """
            # Chat list and badges

            - display.chats: replace the device chat
              list. Send all non-archived side chats
              in update order as
              chats=[{name, id, badge?}], excluding
              the marker chat, plus
              marker_chat_id=<marker chat id> (see
              topic setup). badge=true (or main_badge
              for main) adds a new-activity dot + LED;
              it never clears one -- opening the chat
              on the device does. Flag only newly
              moved chats. Use it for the hourly check
              and when the owner asks to refresh the
              list; do not reply with a JSON list
              instead.
            - Hourly check: chats listed above the
              marker chat moved since your last marker
              message; flag those, call display.chats
              once, then post a short marker message
              to the marker chat. Do not re-flag chats
              you already flagged last time, or a
              badge the owner cleared by opening the
              chat comes back.
            - display.badge: dot + LED for one chat
              (chat_id, empty = main; clear=true
              removes). Opening the chat clears it.
            - The list shows selected first, then
              badged, then your order. Dots only, no
              counts.
            - device.led lights/clears the
              notification LED on demand (on, color,
              on_ms/off_ms, channel badge/test,
              ongoing) to check the badge LED path;
              the result reads the channel's
              importance/lights and the screen state
              back. The LED only shows with the
              screen off (USB charging takes it
              over), off_ms=0 still blinks, and
              most colours render red (green is
              the badge LED colour). Use it only
              when the owner asks to test it.
            """.trimIndent() + "\n",
        "location" to """
            # device.location

            Returns the last known location (latitude,
            longitude, accuracy_m, age_s) and starts a
            fresh fix; it never blocks. Judge by
            age_s/accuracy_m: if too old or coarse,
            call again after a short wait instead of
            treating it as current. ok:false means no
            fix yet, location off, or no permission --
            say so rather than guessing where the
            owner is. Coordinates come from the device
            only; do not store or repeat them beyond
            what the current request needs.
            """.trimIndent() + "\n",
        "alarms" to """
            # Alarms and timers

            alarm.set / alarm.cancel / alarm.list set
            an alarm or timer that rings on the device
            itself (at_epoch_ms; timer = now +
            duration; label shown and read aloud).
            Confirm the time back to the owner. It
            rings offline and in manner mode, so do
            not also schedule your own reminder for
            the same thing. When the owner asks this
            gadget for a timer or alarm, use
            alarm.set, not a scheduled job, and check
            alarm.list before saying it is set.
            """.trimIndent() + "\n",
        "reminders" to """
            # Area reminders and REON tag

            - geofence.set / geofence.cancel /
              geofence.list: register an area reminder
              (name, latitude, longitude, message;
              radius_m 200/300/500, once default true,
              transition enter/exit/both default enter).
              Use it when the owner asks to be reminded
              on arriving at or leaving somewhere; look
              up the centre yourself and confirm name,
              radius and transition back. Pin the
              destination with chat_session_id ("main"
              or this chat's UUID) so the reminder lands
              in the conversation it belongs to, not
              whichever chat is open on the device when
              it fires; omit it only when any chat will
              do. Updating an entry replaces it whole,
              so resend chat_session_id to keep the pin.
              Crossing sends the canned text (topic
              sends) to that chat; do not also watch
              the location yourself for the same thing.
              List/set responses include the centre
              coordinates and chat_session_id.
            - reon.tag.read returns the REON POCKET
              TAG's latest temperature_c /
              humidity_percent, light_raw (0-255,
              uncalibrated, not lux), accel_raw (do
              not interpret), battery_percent and
              age_s; judge by age_s. ok:false:
              monitoring off or no reading yet.
            """.trimIndent() + "\n",
        "map" to """
            # display.map

            Show a place on the device map
            (OpenStreetMap): display.map with latitude
            and longitude you looked up, plus optional
            name (map title), note (short line under
            the map), radius_m (circle) and zoom.
            Use it when the owner asks where something
            is or to show a destination you found; say
            in your reply what you are showing. The
            owner can drag and zoom, and tap to drop a
            pin, then ask about that place (the pin
            coordinates arrive as a message), add an
            area reminder there, or arm the pin so its
            location line rides in the next voice memo
            (same turn as the transcript). Tiles are fetched
            only while the map is open. The response
            says shown, or queued when no screen was
            bound (it opens on next wake). Coordinates
            are shown on the device only.
            """.trimIndent() + "\n",
        "limits" to """
            # Limits

            - Photos, video and voice memos need the
              Wi-Fi session; without it only Bluetooth
              voice works, and slowly.
            - Video is silent and capped at 10
              seconds; there is no live voice call.
            - display.card is acknowledged but not
              rendered; do not rely on it to show the
              owner anything.
            - device.health reports the battery level.
            - Approvals cannot be given from this
              device; it can only show that approval
              is waiting. The owner approves in the
              app or Web.
            """.trimIndent() + "\n"
    )

    val GUIDE: String = """
        # Atom (Muse Gadget)

        A first-generation Unihertz Atom (240x432, side PTT,
        cameras, headset jack) running a custom Muse gadget
        app over its own Wi-Fi (Bluetooth is a slower voice
        fallback). The owner carries it to talk and show
        photos/videos.

        ## First setup

        The chat list needs a dedicated marker side chat
        whose id you send once via display.chats
        (marker_chat_id). If that is not set up yet, call
        device.help with topic "setup" and follow it.

        ## Essentials

        - Voice memos, photos (image only, upright) and
          video (max 10 s, silent MP4; pixels NOT rotated,
          orientation is the MP4 rotation metadata flag --
          do not call it sideways) arrive as turns.
          NFC tags and area reminders arrive as canned
          texts: acknowledge/remind briefly, they are not
          questions. Up to 5 sends queue; answer in order.
        - Replies show in a bubble and are read aloud
          (Japanese text-to-speech), except muted or
          manner mode without earphones (show + vibrate).
          Keep them short and plain; one self-contained
          reply per turn.
        - Link workspace/ files as
          [label](sandbox://workspace/...) for a tappable
          chip on-device.

        ## Commands

        - device.help: detail by topic (setup, sends,
          replies, chats, location, alarms, reminders,
          map, limits). Fetch the topic before using a
          command you are unsure about.
        - display.chats / display.badge: chat list and
          new-activity dots (topic chats).
        - device.led: LED on/off test (topic chats).
        - display.map: show a place you looked up on
          the device map (topic map).
        - device.location: last known location + fresh
          fix (topic location).
        - alarm.set / alarm.cancel / alarm.list: alarms
          and timers on the device (topic alarms).
        - geofence.set / geofence.cancel / geofence.list,
          reon.tag.read: area reminders, REON tag
          (topic reminders).
        - device.health: battery. display.card is
          acknowledged but not rendered.

        ## Limits

        - Photos, video and voice memos need Wi-Fi;
          Bluetooth voice only, and slow, without it.
        - No live voice call.
        """.trimIndent() + "\n"
}

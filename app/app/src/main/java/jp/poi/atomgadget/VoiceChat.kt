package jp.poi.atomgadget

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Phase 2 W3 voice-memo chat, pure-JVM parts: WAV wrapping, the
 * /chat/stream voice-note payload, and reply-turn tracking over the
 * /chat/subscribe event stream. No Android imports, so
 * test-voice.sh covers this on the JVM.
 *
 * Shapes follow the SDK Linux reference (link_client.py send_voice /
 * subscribe_chat, muse_turn.py MuseTurn + service.py _ReplyReader),
 * simplified for a gadget that posts to the main chat and presents
 * one reply per PTT turn:
 *  - the subscription opens before the message goes;
 *  - events before the send acknowledgement are held, then routed;
 *  - a reply counts when it follows our message's own message.user
 *    event or names our message (or a taken reply) as its parent;
 *    parent fields follow the reference's Python `or` semantics —
 *    an empty reply_to_message_id is no parent, not a foreign one
 *    (0.9.1 device log: message_start carried reply_to_message_id=""
 *    and the reply was ignored as foreign-parent; text deltas name
 *    the reply itself in parent_message_id). Inside the open window
 *    an unregistered reply auto-registers on message_start /
 *    text_append / message_done;
 *  - the turn is complete when every taken reply is done and Muse
 *    is idle/finished or quiet for REPLY_QUIET_MS (muse_turn.py
 *    complete()), but a turn with no reply text yet is NOT discarded
 *    on complete() alone: service.py send_and_wait returns blank
 *    only on settled() (terminal task + grace) or its deadline.
 *    0.9.0 discarded empty turns after 3 s quiet, before the reply
 *    was generated; presentationReady()/timedOut() mirror the
 *    reference wait.
 * Outside a turn, nothing is presented unless the text carries the
 * [to_atom] marker (the StopWatch fork's [to_stopwatch] rule,
 * 024-REF-MUSESTOPWATCH.md) — or the speak-all-replies setting
 * (0.13.6) is on, in which case every assistant message in the
 * subscribed chat is presented.
 */
object VoiceMemo {
    /** link_client.py MAX_VOICE_BYTES. */
    const val MAX_WAV_BYTES = 2 * 1024 * 1024

    /** 16 kHz mono PCM16: 60 s is 1.92 MB, inside the 2 MiB cap. */
    const val MAX_RECORD_MS = 60_000L

    /**
     * Canonical 44-byte RIFF/WAVE header + PCM16 LE samples, as the
     * ESP32 voice note (16 kHz mono; esp32/main/voice.h). [pcm] is
     * little-endian PCM16; an odd trailing byte is dropped.
     */
    fun wrapWav(pcm: ByteArray, sampleRateHz: Int = 16000): ByteArray {
        val dataSize = pcm.size - (pcm.size % 2)
        val out = ByteArrayOutputStream(44 + dataSize)
        fun ascii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun u32(v: Int) {
            out.write(v and 0xff); out.write((v ushr 8) and 0xff)
            out.write((v ushr 16) and 0xff); out.write((v ushr 24) and 0xff)
        }
        fun u16(v: Int) {
            out.write(v and 0xff); out.write((v ushr 8) and 0xff)
        }
        ascii("RIFF"); u32(36 + dataSize); ascii("WAVE")
        ascii("fmt "); u32(16); u16(1) // PCM
        u16(1) // mono
        u32(sampleRateHz)
        u32(sampleRateHz * 2) // byte rate
        u16(2) // block align
        u16(16) // bits per sample
        ascii("data"); u32(dataSize)
        out.write(pcm, 0, dataSize)
        return out.toByteArray()
    }

    /**
     * POST /chat/stream body for a voice note (link_client.py
     * send_voice): items carry the file. session_id (0.13.4)
     * targets a side chat when set; omitted = main chat, like
     * the BLE PTT transcription.
     * output_modality "text" is explicit (iOS finding: accepted,
     * text reply returns; server TTS is not relied on — the Atom
     * speaks with Android TTS). device "mcu-wearable" asks for short
     * plain sentences (link_client.py send_chat docstring).
     */
    fun payloadJson(
        nodeId: String, wav: ByteArray,
        sessionId: String? = null, message: String = ""
    ): String {
        require(wav.isNotEmpty() && wav.size <= MAX_WAV_BYTES) {
            "voice note must contain at most 2 MiB of WAV audio"
        }
        // A non-blank message (0.20.40, record 146: the
        // map-pin location line) rides both in the
        // message field and as a text item before the
        // file, mirroring PhotoMessage's fallback shape,
        // so it lands in the same turn as the transcript
        // whichever of the two the server reads.
        val items = mutableListOf<LinkedHashMap<String, Any?>>()
        if (message.isNotBlank()) {
            items.add(linkedMapOf("type" to "text", "text" to message))
        }
        items.add(
            linkedMapOf<String, Any?>(
                "type" to "file",
                "mime_type" to "audio/wav",
                "filename" to "voice_note.wav",
                "data_base64" to Base64.getEncoder().encodeToString(wav)
            )
        )
        val body = linkedMapOf<String, Any?>(
            "message" to message,
            "device_id" to nodeId,
            "output_modality" to "text",
            "device" to "mcu-wearable",
            "items" to items
        )
        if (!sessionId.isNullOrEmpty()) body["session_id"] = sessionId
        return MiniJson.stringify(body)
    }
}

/**
 * POST /chat/stream body for a plain text turn (0.14.4,
 * link_client.py send_chat): message only, no items.
 * Used for the side-chat list request; the reply arrives
 * through the same turn tracker as a voice memo.
 */
object TextMessage {
    fun payloadJson(nodeId: String, message: String, sessionId: String? = null): String {
        val body = linkedMapOf<String, Any?>(
            "message" to message,
            "device_id" to nodeId,
            "output_modality" to "text",
            "device" to "mcu-wearable"
        )
        if (!sessionId.isNullOrEmpty()) body["session_id"] = sessionId
        return MiniJson.stringify(body)
    }
}

/**
 * POST /chat/stream body for a camera photo (0.15.0;
 * image-only since 0.15.1). 0.15.0 followed link_client.py
 * send_image: a text item ("写真を撮りました。見てください。")
 * before the image item. Muse Charm sends no text, so
 * 0.15.1 tries image-only, mirroring the voice note shape
 * (message "", items carry the attachment alone). The image
 * item is type "image", not "file" (that is the voice
 * note's shape; the ESP32 photo head in muse_chat_priv.h
 * agrees). At most 2 MiB of JPEG (check_image). No device
 * "mcu-wearable": send_image does not set it, so neither
 * do we. Fallback if image-only is rejected or ignored:
 * pass a non-blank [message] again — it restores both the
 * text item and the message field (see 045-CAMERA.md).
 */
object PhotoMessage {
    fun payloadJson(
        nodeId: String,
        jpeg: ByteArray,
        sessionId: String? = null,
        message: String = ""
    ): String {
        require(jpeg.isNotEmpty() && jpeg.size <= CameraPhoto.MAX_IMAGE_BYTES) {
            "image must contain at most 2 MiB of JPEG"
        }
        val items = mutableListOf<LinkedHashMap<String, Any?>>()
        if (message.isNotBlank()) {
            items.add(linkedMapOf("type" to "text", "text" to message))
        }
        items.add(
            linkedMapOf<String, Any?>(
                "type" to "image",
                "mime_type" to "image/jpeg",
                "filename" to "photo.jpg",
                "data_base64" to Base64.getEncoder().encodeToString(jpeg)
            )
        )
        val body = linkedMapOf<String, Any?>(
            "message" to message,
            "output_modality" to "text",
            "device_id" to nodeId,
            "items" to items
        )
        if (!sessionId.isNullOrEmpty()) body["session_id"] = sessionId
        return MiniJson.stringify(body)
    }
}

/**
 * POST /chat/stream body for a camera video (0.15.2).
 * No SDK reference sends video to chat — protocols/VIDEO.md
 * is phone -> gadget streaming — so this mirrors the voice
 * note's generic attachment shape (type "file", the shape
 * the server already accepts for audio/wav) with
 * video/mp4, message "" and no text item, like the
 * image-only photo since 0.15.1. Whether the server
 * renders it as a playable video or a plain file
 * attachment is a device-check item (045-CAMERA.md);
 * fallback if "file" is ignored: type "video".
 */
object VideoMessage {
    fun payloadJson(
        nodeId: String,
        mp4: ByteArray,
        sessionId: String? = null
    ): String {
        require(mp4.isNotEmpty() && mp4.size <= CameraPhoto.MAX_VIDEO_BYTES) {
            "video must contain at most 2 MiB of MP4"
        }
        val body = linkedMapOf<String, Any?>(
            "message" to "",
            "output_modality" to "text",
            "device_id" to nodeId,
            "items" to listOf(
                linkedMapOf<String, Any?>(
                    "type" to "file",
                    "mime_type" to "video/mp4",
                    "filename" to "video.mp4",
                    "data_base64" to
                        Base64.getEncoder().encodeToString(mp4)
                )
            )
        )
        if (!sessionId.isNullOrEmpty()) body["session_id"] = sessionId
        return MiniJson.stringify(body)
    }
}

/**
 * POST /chat/subscribe body (link_client.py subscribe_chat):
 * {"session_id": ...} for a side chat, {} for main. A side
 * chat that has never been spoken to answers 404 until the
 * first /chat/stream creates it; WifiSession reopens the
 * subscription after the first acknowledged send.
 */
object ChatSubscribe {
    fun bodyJson(sessionId: String?): String =
        if (sessionId.isNullOrEmpty()) "{}"
        else MiniJson.stringify(mapOf("session_id" to sessionId))
}

/**
 * muse_turn.py _strip_controls: C0/C1 except tab/newline, lone
 * surrogates. Valid surrogate pairs (emoji etc.) are kept — the
 * 0.10.0 version dropped every surrogate code unit, silently
 * deleting all astral characters (review #8).
 */
internal fun stripControls(text: String): String {
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        val code = c.code
        when {
            Character.isHighSurrogate(c) &&
                i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                sb.append(c); sb.append(text[i + 1]); i += 2
            }
            (code < 0x20 && c != '\t' && c != '\n') ||
                code in 0x7f..0x9f || code in 0xd800..0xdfff -> i++
            else -> { sb.append(c); i++ }
        }
    }
    return sb.toString()
}

/**
 * User utterance from a message.user payload (0.13.2, for chat
 * history). Shape per the SDK references: terminal_chat.py
 * LiveUsers reads display_text, then content, then text, and
 * waits while display_text_ready is false; the ESP32 chat link
 * (muse_chat_link.c on_row) notes a voice-note row reads
 * "<transcript>\n[file:audio/wav ...]", or "[Voice note]"
 * before transcription lands. So: same precedence, and treat
 * the placeholder / not-ready row as no text yet — a later
 * row for the same message carries the transcript. Since
 * record 98 the attachment suffix is kept: the display
 * parser (MediaRefs) splits it into a tappable chip, and an
 * attachment-only row (a photo sent with no caption) still
 * produces a bubble instead of vanishing. A structured
 * transcript (role=user text items, mirroring
 * transcriptText) is a last fallback.
 * Returns null when nothing usable is present.
 */
internal fun userUtteranceText(
    payload: Map<String, Any?>,
    messageId: String? = null
): String? {
    if (payload["display_text_ready"] == false) return null
    var raw = listOf("display_text", "content", "text")
        .firstNotNullOfOrNull { payload[it] as? String }
    if (raw == null) {
        val transcript = payload["transcript"]
        raw = if (transcript is String) {
            transcript
        } else {
            userTranscriptText(transcript, messageId).takeIf { it.isNotEmpty() }
        }
    }
    if (raw == null) return null
    val text = stripControls(raw).trim()
    // Placeholder row (transcript not landed yet), with or
    // without its attachment suffix: wait for the update.
    if (text.isEmpty() || text == "[Voice note]" ||
        text.startsWith("[Voice note]\n")
    ) {
        return null
    }
    return text.take(64 * 1024)
}

/** Structured-transcript fallback: role=user text items only. */
private fun userTranscriptText(value: Any?, messageId: String?): String {
    val map = value as? Map<*, *> ?: return ""
    val messages = map["messages"] as? List<*> ?: return ""
    val users = messages.filterIsInstance<Map<*, *>>()
        .filter { it["role"] == "user" }
    val matched = if (messageId != null) {
        users.filter { it["id"] == messageId }.ifEmpty { users }
    } else {
        users
    }
    if (matched.isEmpty()) return ""
    val content = matched.last()["content"] as? List<*> ?: return ""
    return content.filterIsInstance<Map<*, *>>()
        .filter { it["type"] == "text" }
        .mapNotNull { it["text"] as? String }
        .joinToString("\n")
}

/**
 * Assistant text candidates in the SDK precedence order.
 * display_text is a rendered form: on device (2026-12-20)
 * a reply containing sandbox://workspace links arrived
 * with display_text reduced to the link labels only
 * ("ごま" / "記録"), while the raw Markdown form is in
 * content / text / transcript when present. Prefer a
 * candidate that still carries sandbox links so the
 * media chips (record 99) can be built; otherwise keep
 * the SDK precedence, skipping blank candidates (an
 * empty display_text must not hide the transcript).
 */
internal fun preferredAssistantText(
    payload: Map<String, Any?>,
    messageId: String? = null
): String? {
    val candidates = mutableListOf<String>()
    for (key in listOf("display_text", "content", "text")) {
        (payload[key] as? String)?.let { candidates.add(it) }
    }
    // Structured content blocks are not a String: the old
    // candidate walk silently dropped them, media refs and
    // all (record 109). Their text blocks are a candidate.
    structuredContentText(payload["content"])
        .takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
    val transcript = payload["transcript"]
    if (transcript is String) {
        candidates.add(transcript)
    } else {
        assistantTranscriptText(transcript, messageId)
            .takeIf { it.isNotEmpty() }?.let { candidates.add(it) }
    }
    val chosen = candidates.firstOrNull {
        it.contains("sandbox://workspace/")
    } ?: candidates.firstOrNull { it.isNotBlank() }
        ?: return null
    // Refs may live outside the text candidates entirely
    // (attachment/content blocks carrying a sandbox link
    // or media tag in some nested string). Recover those
    // as chips instead of losing them with the block.
    return withMissingMediaRefs(
        chosen, assistantMediaDonorText(payload))
}

/** Text blocks of a structured content list, joined. */
private fun structuredContentText(value: Any?): String {
    val blocks = value as? List<*> ?: return ""
    return blocks.filterIsInstance<Map<*, *>>()
        .filter { it["type"] == "text" }
        .mapNotNull { it["text"] as? String }
        .joinToString("\n")
}

private val mediaTagShape =
    Regex("""\[(?:image|audio|video|file):[^\]]*\]""")

/**
 * Every nested string in [payload] that carries a
 * sandbox://workspace link or a media tag, joined as a
 * donor for [withMissingMediaRefs]. Bounded walk; the
 * strings themselves are never logged.
 */
internal fun assistantMediaDonorText(
    payload: Map<String, Any?>
): String {
    val found = mutableListOf<String>()
    fun walk(value: Any?, depth: Int) {
        if (depth > 6 || found.size >= 32) return
        when (value) {
            is String -> if (value.length <= 64 * 1024 &&
                (value.contains("sandbox://workspace/") ||
                    mediaTagShape.containsMatchIn(value))
            ) found.add(value)
            is Map<*, *> -> value.values.forEach {
                walk(it, depth + 1)
            }
            is List<*> -> value.take(64).forEach {
                walk(it, depth + 1)
            }
        }
    }
    walk(payload, 0)
    return found.joinToString("\n")
}

/**
 * Shape-only diagnostic for an assistant payload
 * (record 109): key names, candidate types/lengths and
 * whether each carries sandbox/media refs, plus nested
 * block types. No text, labels, paths or ids, so logcat
 * can prove whether the server sent refs at all and in
 * which field, without leaking the reply.
 */
internal fun assistantPayloadShape(
    payload: Map<String, Any?>?
): String {
    if (payload == null) return "payload=null"
    fun kind(value: Any?): String = when (value) {
        null -> "null"
        is String -> "str${value.length}" +
            (if (value.contains("sandbox://workspace/")) "+sandbox" else "") +
            (if (mediaTagShape.containsMatchIn(value)) "+tag" else "")
        is Map<*, *> -> "map${value.size}"
        is List<*> -> "list${value.size}"
        is Boolean -> "bool"
        is Number -> "num"
        else -> "other"
    }
    fun blockTypes(value: Any?): String {
        val blocks = value as? List<*> ?: return "-"
        val types = blocks.filterIsInstance<Map<*, *>>()
            .mapNotNull { it["type"] as? String }
            .map { t ->
                t.takeIf {
                    it.length <= 32 && it.all { c ->
                        c.isLetterOrDigit() || c in "_-"
                    }
                } ?: "?"
            }
        return if (types.isEmpty()) "-" else types.joinToString(",")
    }
    val donor = assistantMediaDonorText(payload)
    return "keys=${payload.keys.sorted()} " +
        "display=${kind(payload["display_text"])} " +
        "content=${kind(payload["content"])}" +
        "[${blockTypes(payload["content"])}] " +
        "text=${kind(payload["text"])} " +
        "transcript=${kind(payload["transcript"])} " +
        "donorRefs=${MediaRefs.parse(donor).refs.size}"
}

/** Structured-transcript assistant text items only. */
internal fun assistantTranscriptText(
    value: Any?, messageId: String?
): String {
    val map = value as? Map<*, *> ?: return ""
    val messages = map["messages"] as? List<*> ?: return ""
    val allAssistants = messages.filterIsInstance<Map<*, *>>()
        .filter { it["role"] == "assistant" }
    // Id match preferred; a message_done routed into this
    // turn whose transcript ids differ still carries the
    // final text, so fall back to its last assistant entry
    // rather than presenting nothing.
    val assistants = if (messageId != null) {
        allAssistants.filter { it["id"] == messageId }
            .ifEmpty { allAssistants }
    } else {
        allAssistants
    }
    if (assistants.isEmpty()) return ""
    val content = assistants.last()["content"] as? List<*> ?: return ""
    return content.filterIsInstance<Map<*, *>>()
        .filter { it["type"] == "text" }
        .mapNotNull { it["text"] as? String }
        .joinToString("\n")
}

/**
 * Append media refs present in [donor] but missing from
 * [base] as image-form sandbox links (chip only, no
 * extra prose). The streamed delta text carries the raw
 * Markdown links, but the completion payload's
 * display_text may have reduced them to labels; without
 * this the final bubble loses the chips the stream had.
 */
internal fun withMissingMediaRefs(base: String, donor: String): String {
    if (!donor.contains("sandbox://workspace/") &&
        !mediaTagShape.containsMatchIn(donor)) return base
    val have = MediaRefs.parse(base).refs.map { it.path }.toSet()
    val missing = MediaRefs.parse(donor).refs
        .filter { it.path.startsWith("workspace/") }
        .filter { it.path !in have }
        .distinctBy { it.path }
    if (missing.isEmpty()) return base
    val links = missing.joinToString("\n") { ref ->
        val label = (ref.label ?: ref.basename)
            .replace("[", "").replace("]", "")
        val path = ref.path
            .replace("%", "%25").replace(" ", "%20")
            .replace("(", "%28").replace(")", "%29")
        "![$label](sandbox://$path)"
    }
    return if (base.isBlank()) links else base.trimEnd() + "\n\n" + links
}

/**
 * GET /chat/history parsing (0.13.2). Shape per the SDK ESP32
 * apps chat (muse_apps_chat.c): {"ok": true, "result":
 * {"chat_events": [{"role", "display_text", "event_name",
 * "message_id"}, ...], "has_more": ...}}. Entries are taken
 * in feed order (oldest first, as the ESP32 store inserts
 * them before live messages), deduped by message_id keeping
 * the last row (a voice note's transcript update), filtered
 * to user/assistant text, and paired user -> assistant into
 * turns. No timestamp field is documented, so turns carry 0
 * unless a numeric timestamp field is present; the UI hides
 * the time then. Frame bound: the ESP32 asks limit=1 because
 * its inbound buffer is 12-17 KB; this client buffers 1 MiB
 * (Linux README: modest history pages), so WifiSession tries
 * a larger limit and steps down on overflow/failure.
 */
object ChatHistoryFetch {
    /** Request limits, largest first (see class doc). */
    val LIMIT_LADDER = listOf(48, 16, 4)

    /**
     * Limits for one fetch (0.13.5). A side chat starts smaller:
     * limit=48 with session_id timed out on device (15 s) while
     * the main chat answered 112 KB fine, so step 16 -> 4 -> 1
     * (the ESP32's limit=1 floor) instead of giving up.
     */
    fun ladderFor(sessionId: String?): List<Int> =
        if (sessionId.isNullOrEmpty()) LIMIT_LADDER
        else listOf(16, 4, 1)

    /**
     * GET path for one history page. session_id query (0.13.4)
     * targets a side chat; undocumented for history (the SDK
     * documents it for stream/subscribe), so a non-2xx simply
     * falls back to local history in WifiSession.
     */
    fun path(limit: Int, sessionId: String?): String =
        if (sessionId.isNullOrEmpty()) "/chat/history?limit=$limit"
        else "/chat/history?limit=$limit&session_id=$sessionId"

    /** Entry count of a history response, -1 when malformed. */
    fun entryCount(response: Map<String, Any?>): Int =
        entries(response)?.size ?: -1

    /**
     * Shape-only summary of fetched assistant rows
     * (record 109): how many, how many carry sandbox refs
     * in display_text vs anywhere, and the key union.
     * No text/paths/ids.
     */
    fun assistantShapeSummary(response: Map<String, Any?>): String {
        val raw = entries(response) ?: return "entries=null"
        var assistants = 0
        var displaySandbox = 0
        var donorRefs = 0
        val keys = sortedSetOf<String>()
        for (item in raw) {
            val entry = item as? Map<*, *> ?: continue
            val role = entry["role"] as? String
            if (role != "assistant" &&
                entry["event_name"] != "message.assistant") continue
            assistants++
            entry.keys.filterIsInstance<String>().forEach { keys.add(it) }
            @Suppress("UNCHECKED_CAST")
            val map = entry as Map<String, Any?>
            if ((map["display_text"] as? String)
                    ?.contains("sandbox://workspace/") == true
            ) displaySandbox++
            donorRefs += MediaRefs.parse(
                assistantMediaDonorText(map)).refs.size
        }
        return "assistants=$assistants " +
            "displaySandbox=$displaySandbox donorRefs=$donorRefs keys=$keys"
    }

    private fun entries(response: Map<String, Any?>): List<*>? {
        @Suppress("UNCHECKED_CAST")
        val result = (response["result"] as? Map<String, Any?>) ?: response
        return result["chat_events"] as? List<*>
    }

    /**
     * Paired turns, oldest first, newest [ChatHistory.MAX_TURNS].
     * [mediaDonors] maps message id to live-streamed text
     * for that reply (record 109): a fetched row whose
     * display_text is label-only gets its chips back from
     * the delta text the stream carried.
     */
    fun parseTurns(
        response: Map<String, Any?>,
        mediaDonors: Map<String, String> = emptyMap()
    ): List<ChatTurn> {
        val raw = entries(response) ?: return emptyList()
        // Dedup by message id, last row wins (transcript update).
        val byId = LinkedHashMap<String, Map<*, *>>()
        val anonymous = mutableListOf<Map<*, *>>()
        for (item in raw) {
            val entry = item as? Map<*, *> ?: continue
            val id = (entry["message_id"] as? String)
                ?: (entry["id"] as? String)
            if (id.isNullOrEmpty()) {
                anonymous.add(entry)
            } else {
                // Replace in place: a transcript update keeps
                // the message's original position for pairing.
                byId[id] = entry
            }
        }
        // Anonymous rows keep feed order relative to nothing
        // better; in practice every row carries an id.
        val ordered = byId.values.toList() + anonymous
        val turns = mutableListOf<ChatTurn>()
        var pendingUser: String? = null
        var pendingTs = 0L
        fun flushUserOnly() {
            pendingUser?.let {
                turns.add(ChatTurn(pendingTs, "", it))
                pendingUser = null
            }
        }
        for (entry in ordered) {
            @Suppress("UNCHECKED_CAST")
            val map = entry as Map<String, Any?>
            if (map["display_text_ready"] == false) continue
            val role = (map["role"] as? String) ?: when (map["event_name"]) {
                "message.user" -> "user"
                "message.assistant" -> "assistant"
                else -> null
            }
            val id = (map["message_id"] as? String)
                ?: (map["id"] as? String)
            when (role) {
                "user" -> {
                    val text = userUtteranceText(map, id) ?: continue
                    flushUserOnly()
                    pendingUser = text
                    pendingTs = timestampMs(map)
                }
                "assistant" -> {
                    val fetched = assistantText(map, id) ?: continue
                    val donor = id?.let { mediaDonors[it] }
                    val text = if (donor.isNullOrEmpty()) fetched
                        else withMissingMediaRefs(fetched, donor)
                    turns.add(ChatTurn(
                        timestampMs(map).takeIf { it > 0 } ?: pendingTs,
                        text, pendingUser
                    ))
                    pendingUser = null
                }
                else -> continue
            }
        }
        flushUserOnly()
        return turns.takeLast(ChatHistory.MAX_TURNS)
    }

    private fun assistantText(
        payload: Map<String, Any?>, messageId: String?
    ): String? {
        // Sandbox-link-bearing candidate wins over the
        // label-only display_text (see preferredAssistantText),
        // so history chips match the live bubble.
        val raw = preferredAssistantText(payload, messageId)
            ?: return null
        // Same shaping as the live bubble (0.13.10, review #4):
        // [[hatch_widget:...]] embed tokens are chat-UI machinery
        // and must not show in fetched history either.
        val text = SpokenText.displayText(raw)
        return text.takeIf { it.isNotEmpty() }?.take(64 * 1024)
    }

    private fun timestampMs(entry: Map<String, Any?>): Long {
        for (key in listOf("timestamp_ms", "created_at_ms", "ts_ms")) {
            (entry[key] as? Number)?.let { return it.toLong() }
        }
        for (key in listOf("timestamp", "created_at", "ts")) {
            (entry[key] as? Number)?.let {
                val v = it.toLong()
                return if (v in 1 until 10_000_000_000L) v * 1000 else v
            }
        }
        return 0L
    }
}

/**
 * Reply text shaping for display and TTS (0.13.6). Replies can
 * carry chat-UI machinery that means nothing on the gadget:
 * [[hatch_widget:...]] embed tokens (stripped for the bubble
 * too), sandbox:// file links, bare URLs and Markdown syntax
 * (stripped for speech; link labels are kept). Speech is capped
 * at [MAX_SPOKEN_CHARS] with an "以下省略" tail; the bubble
 * keeps the full text. Pure JVM, covered by test-voice.sh.
 */
object SpokenText {
    const val MAX_SPOKEN_CHARS = 500

    private val widgetToken = Regex("""\[\[hatch_widget:[^\]]*\]\]""")
    // Attachment tags (record 98): display chips, never
    // read aloud (the path would be spelled out).
    private val mediaTag =
        Regex("""\[(?:image|audio|video|file):[^\]]*\]""")
    private val mdImage = Regex("""!\[([^\]]*)\]\([^)]*\)""")
    private val mdLink = Regex("""\[([^\]]*)\]\([^)]*\)""")
    private val bareUrl = Regex("""(?:https?|sandbox)://\S+""")
    private val codeFence = Regex("""(?m)^```[^\n]*$""")
    private val heading = Regex("""(?m)^#{1,6}\s+""")
    private val blockquote = Regex("""(?m)^>\s?""")
    private val listMarker = Regex("""(?m)^\s*(?:[-*+]|\d+[.)])\s+""")
    private val tableRule = Regex("""(?m)^\|?[\s:|-]+\|?$""")
    // Single "_" only counts as emphasis at a word edge
    // (0.13.10): identifiers/file names like foo_bar keep their
    // underscores, while _強調_ still strips.
    private val emphasis = Regex(
        """(\*\*|__|\*|~~|`+|(?<![A-Za-z0-9])_|_(?![A-Za-z0-9]))"""
    )

    /** Bubble text: embed tokens removed, the rest untouched. */
    fun displayText(text: String): String =
        stripControls(widgetToken.replace(text, "")).trim()

    /** TTS text: plain sentences, URLs dropped, length capped. */
    fun format(text: String): String {
        var s = displayText(text)
        s = mediaTag.replace(s, "")
        s = mdImage.replace(s) { it.groupValues[1] }
        s = mdLink.replace(s) { it.groupValues[1] }
        s = bareUrl.replace(s, "")
        s = codeFence.replace(s, "")
        s = heading.replace(s, "")
        s = blockquote.replace(s, "")
        s = listMarker.replace(s, "")
        s = tableRule.replace(s, "")
        s = s.replace("|", " ")
        s = emphasis.replace(s, "")
        s = s.lines().map { it.trim() }
            .filter { it.isNotEmpty() }.joinToString("\n")
            .replace(Regex("""[ \t]{2,}"""), " ")
        return if (s.length > MAX_SPOKEN_CHARS) {
            s.take(MAX_SPOKEN_CHARS).trimEnd() + "。以下省略"
        } else {
            s
        }
    }
}

/**
 * Sequential TTS queue (0.13.7). QUEUE_FLUSH dropped the reply
 * being spoken whenever a new one arrived before it finished
 * (visible with speak-all on), and Android's own queue cannot
 * drop individual waiting utterances, so waiting items live
 * here and only one utterance is submitted at a time
 * (QUEUE_ADD). At most [MAX_WAITING] wait behind the active
 * one; beyond that the oldest waiting item is dropped so a
 * burst cannot build up minutes of stale speech. Pure JVM,
 * thread-safe; covered by test-voice.sh.
 */
class SpeechQueue(private val maxWaiting: Int = MAX_WAITING) {
    /**
     * [forced] items (alarm label, record 83 #13-2) speak
     * even when reply TTS is off: TTS-off drops must keep
     * them, and alarm stop drops only them.
     */
    data class Item(
        val id: String,
        val text: String,
        val forced: Boolean = false,
        /**
         * Already re-submitted once after a system-TTS
         * failure (issue #1): a second failure drops the
         * item instead of rebinding in a loop.
         */
        val retried: Boolean = false
    )

    /** Outcome of a selective drop (see dropForced). */
    data class Drop(val dropped: Int, val activeDropped: Boolean)

    private val waiting = ArrayDeque<Item>()
    private var active: Item? = null

    /**
     * Enqueue; returns the dropped waiting item, if any.
     * Beyond the cap the oldest non-forced waiting item
     * goes first, so a reply burst cannot evict a forced
     * alarm utterance; all-forced falls back to oldest.
     */
    @Synchronized
    fun enqueue(item: Item): Item? {
        var dropped: Item? = null
        while (waiting.size >= maxWaiting) {
            val idx = waiting.indexOfFirst { !it.forced }
            dropped = if (idx >= 0) {
                waiting.removeAt(idx)
            } else {
                waiting.removeFirst()
            }
        }
        waiting.addLast(item)
        return dropped
    }

    /** Move the head to active if idle; null when busy/empty. */
    @Synchronized
    fun next(): Item? {
        if (active != null) return null
        val item = waiting.removeFirstOrNull() ?: return null
        active = item
        return item
    }

    /**
     * Move the active item back to the head of the
     * waiting queue for re-submission on a rebound
     * system-TTS engine (issue #1), preserving order
     * ahead of everything already waiting and keeping
     * [Item.forced]. Returns the requeued item, or
     * null when [id] is stale, or when the item was
     * already retried and [resetRetry] is false (the
     * caller then finishes/drops it). An engine switch
     * passes resetRetry = true: restarting on the new
     * engine is not the failure retry, so a failure
     * there still earns its one retry. The waiting cap
     * is not re-applied: the item was already accepted,
     * and evicting a waiting reply to restart the
     * active one would lose speech the cap had kept.
     */
    @Synchronized
    fun requeueActive(
        id: String, resetRetry: Boolean = false
    ): Item? {
        val current = active ?: return null
        if (current.id != id) return null
        if (current.retried && !resetRetry) return null
        active = null
        val item = current.copy(retried = !resetRetry)
        waiting.addFirst(item)
        return item
    }

    /** Clear the active item when it finishes; false if stale. */
    @Synchronized
    fun finish(id: String): Boolean {
        if (active?.id != id) return false
        active = null
        return true
    }

    /** Drop active + waiting (user interrupt); returns count. */
    @Synchronized
    fun clear(): Int {
        val n = waiting.size + if (active != null) 1 else 0
        waiting.clear()
        active = null
        return n
    }

    /**
     * Drop every non-forced item, keeping forced ones
     * (TTS turned off / still initializing, #13-2). The
     * caller stops the engine iff [Drop.activeDropped],
     * then pumps whatever forced item remains.
     */
    @Synchronized
    fun dropNonForced(): Drop = dropMatching { !it.forced }

    /**
     * Drop every forced item, keeping replies (alarm
     * stopped/snoozed, #13-2). Same caller contract as
     * [dropNonForced].
     */
    @Synchronized
    fun dropForced(): Drop = dropMatching { it.forced }

    private fun dropMatching(match: (Item) -> Boolean): Drop {
        val before = waiting.size
        waiting.removeAll(match)
        var dropped = before - waiting.size
        val activeDropped = active?.let(match) == true
        if (activeDropped) {
            active = null
            dropped++
        }
        return Drop(dropped, activeDropped)
    }

    @Synchronized fun waitingCount(): Int = waiting.size
    /** Any forced (alarm) item waiting (record 145). */
    @Synchronized fun waitingForced(): Boolean =
        waiting.any { it.forced }
    @Synchronized fun activeId(): String? = active?.id
    @Synchronized fun isIdle(): Boolean = active == null && waiting.isEmpty()

    companion object { const val MAX_WAITING = 5 }
}

/**
 * One PTT turn's reply tracking. Feed every /chat/subscribe event;
 * call [acknowledge] with the /chat/stream response once it lands.
 * [complete] + [replyText] decide presentation. Thread-confined by
 * the caller (WifiSession synchronizes). [speakAll] (0.13.6) is
 * read per out-of-turn event so the setting applies live.
 */
class ChatTurnTracker(
    private val speakAll: () -> Boolean = { false },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {

    private class Reply(var text: String = "", var done: Boolean = false)

    private var active = false
    private var acknowledged = false
    private var userIds: Set<String> = emptySet()
    private var sessionId: String? = null
    private var afterNote = false
    private var busy = false
    private var taskFinished = false
    private var lastActivityMs = 0L
    private val replies = LinkedHashMap<String, Reply>()
    /**
     * Replies already shown early (record 91): message id
     * to the trimmed text snapshot that was displayed.
     * A done reply landing while the agent is still busy
     * (e.g. waiting_for_subagents) is an intermediate
     * reply; it goes to the bubble and TTS at once
     * (record 95: display-only until turn end read as a
     * TTS delay), and the final presentation speaks
     * only the diff (see [finalSpokenText]).
     */
    private val earlyDisplayed = LinkedHashMap<String, String>()
    private val ignored = LinkedHashSet<String>()
    private val held = mutableListOf<Map<String, Any?>>()
    private var lastSeq = 0L
    private var lastRowSeq = 0L
    private var turnStartMs = 0L

    /** Why the last fed event was routed/dropped (diagnostics). */
    var lastDecision: String = "none"
        private set

    /**
     * Messages already presented out of turn ([to_atom] or
     * speak-all) or as an own-turn reply, id to the text
     * that was shown, for dedup: the same message can
     * arrive as both delta.message_done and a
     * message.assistant row, and an own-turn reply's row
     * can land after the turn ended. The text is kept
     * (record 112) because the later row is not always a
     * duplicate: on device (2026-12-20) the first form
     * carried only the prose ("送るね。") and the media
     * refs arrived on the updated row for the same id,
     * which plain id dedup discarded — history (refetched
     * on open) showed the chip, the main bubble never did.
     * An update carrying new media refs re-presents.
     */
    private val presentedTexts = LinkedHashMap<String, String>()

    /**
     * Streamed delta text by message id while out of turn
     * (record 109). Web-started replies stream raw
     * Markdown (sandbox links included) in
     * delta.text_append, but the completion row's
     * display_text reduces links to labels; the old
     * out-of-turn path discarded appends entirely, so the
     * chips were gone before presentation/history. Kept
     * bounded; also handed to history fetch as donors.
     */
    private val streamedDonors = LinkedHashMap<String, String>()

    /** Snapshot for history fetch donor merge. */
    fun mediaDonorsSnapshot(): Map<String, String> =
        LinkedHashMap(streamedDonors)

    val isActive: Boolean get() = active

    /**
     * This turn's own user utterance (voice-note transcript),
     * captured from the matching message.user row; null until
     * transcription lands or when the row carries no text.
     * Chat history pairs it with the reply (0.13.2). A later
     * row for the same message replaces an earlier capture.
     */
    var userText: String? = null
        private set

    fun beginTurn() {
        active = true
        acknowledged = false
        userText = null
        userIds = emptySet()
        sessionId = null
        afterNote = false
        busy = false
        taskFinished = false
        lastActivityMs = nowMs()
        turnStartMs = lastActivityMs
        lastDecision = "begin"
        replies.clear()
        earlyDisplayed.clear()
        ignored.clear()
        held.clear()
        // The reference builds a fresh reader per request
        // (service.py send_and_wait), so seq dedup restarts per turn.
        lastSeq = 0
        lastRowSeq = 0
    }

    /**
     * The subscribe stream restarted (session reconnect or
     * side-chat switch, 0.13.10 review #2): seq numbering starts
     * over, so the dedup high-water marks must too — otherwise
     * out-of-turn replies with smaller seq are dropped as
     * duplicates until the next beginTurn(). Presented-id dedup
     * is kept: it is what stops a re-delivered message from
     * presenting twice across the restart.
     */
    fun resetStreamSeq() {
        lastSeq = 0
        lastRowSeq = 0
    }

    fun endTurn() {
        // Replies that were done with text went into replyText()
        // and were presented/spoken by the caller; remember their
        // ids so a late duplicate row is not presented again
        // out of turn (0.13.6). An unfinished/empty reply is not
        // marked: its late final row may still present.
        for ((id, reply) in replies) {
            if (reply.done && reply.text.isNotBlank()) {
                markPresented(id, reply.text.trim())
            }
        }
        active = false
        held.clear()
    }

    private fun markPresented(messageId: String, text: String) {
        presentedTexts.remove(messageId)
        presentedTexts[messageId] = text
        while (presentedTexts.size > MAX_IGNORED) {
            presentedTexts.remove(presentedTexts.keys.first())
        }
    }

    /**
     * Bind the turn to the acknowledged user message
     * (muse_turn.py _acknowledged_message_ids: result.message_id /
     * reply_to_message_id). Returns false when the ack carries no
     * usable id — the caller then presents nothing for this turn.
     */
    fun acknowledge(response: Map<String, Any?>): Boolean {
        @Suppress("UNCHECKED_CAST")
        val result = (response["result"] as? Map<String, Any?>) ?: response
        val ids = listOf("message_id", "reply_to_message_id")
            .mapNotNull { result[it] as? String }
            .filter { it.isNotEmpty() }
            .toSet()
        if (ids.isEmpty()) return false
        userIds = ids
        (result["session_id"] as? String)?.takeIf { it.isNotEmpty() }
            ?.let { sessionId = it }
        acknowledged = true
        lastActivityMs = nowMs()
        val pending = held.toList()
        held.clear()
        for (event in pending) route(event)
        return true
    }

    /**
     * Out-of-turn presentation: bubble [text] plus the
     * [spokenText] diff. A first presentation speaks the
     * whole body; an [updated] re-presentation (same id,
     * new media refs, record 112) speaks only prose that
     * was not in the version already shown, so the chip
     * lands on the main bubble without re-reading it.
     */
    data class OutOfTurnPresentation(
        val text: String,
        val spokenText: String,
        val updated: Boolean
    )

    /**
     * Feed one subscribe event. Returns text to present immediately
     * only out of turn ([to_atom] rule, or every reply when
     * speak-all is on); in-turn replies are presented by the
     * caller once [complete] holds.
     */
    fun feed(event: Map<String, Any?>): String? =
        feedPresentation(event)?.text

    /** [feed] with the spoken diff and update flag. */
    fun feedPresentation(
        event: Map<String, Any?>
    ): OutOfTurnPresentation? {
        if (event["type"] != "event") {
            lastDecision = "dropped:not-event"
            return null
        }
        // Seq dedup (service.py _ReplyReader.take): message rows are
        // numbered apart from live status/delta events.
        val seq = (event["seq"] as? Number)?.toLong()
        if (seq != null) {
            val name = event["event"] as? String
            if (name == "message.user" || name == "message.assistant") {
                if (seq <= lastRowSeq) {
                    lastDecision = "dropped:seq-dup-row"
                    return null
                }
                lastRowSeq = seq
            } else {
                if (seq <= lastSeq) {
                    lastDecision = "dropped:seq-dup"
                    return null
                }
                lastSeq = seq
            }
        }
        if (!active) {
            captureStreamedDonor(event)
            val all = speakAll()
            val presentation = outOfTurnPresentation(event, all)
            lastDecision = when {
                presentation == null -> "idle:ignored"
                presentation.updated -> "idle:updated-media"
                all -> "idle:speak-all"
                else -> "idle:marked"
            }
            return presentation
        }
        if (!acknowledged) {
            if (held.size < MAX_HELD_EVENTS) held.add(event)
            lastDecision = "held:pre-ack"
            return null
        }
        route(event)
        return null
    }

    private fun route(event: Map<String, Any?>) {
        @Suppress("UNCHECKED_CAST")
        val payload = event["payload"] as? Map<String, Any?> ?: run {
            lastDecision = "dropped:no-payload"
            return
        }
        val chat = ((payload["session_id"] as? String)
            ?: (event["session_id"] as? String))?.takeIf { it.isNotEmpty() }
        if (chat != null && sessionId != null && chat != sessionId) {
            lastDecision = "dropped:other-session"
            return
        }
        val name = event["event"] as? String ?: run {
            lastDecision = "dropped:no-event-name"
            return
        }
        val messageId = listOf(
            payload["message_id"], event["message_id"], payload["id"]
        ).firstNotNullOfOrNull { (it as? String)?.takeIf { s -> s.isNotEmpty() } }
        if (name == "message.user") {
            afterNote = messageId != null && messageId in userIds
            if (afterNote) {
                // Own turn only: another message's row (which
                // closes the window) never becomes our utterance.
                userUtteranceText(payload, messageId)?.let { userText = it }
            }
            lastDecision = if (afterNote) {
                "message.user:match(window-open)"
            } else {
                "message.user:mismatch(window-closed)"
            }
            return
        }
        // Reference: payload.get("reply_to_message_id") or
        // payload.get("parent_message_id") — empty string is falsy
        // there, so it must not mask parent_message_id or count as
        // a foreign parent here. parent_agent_id is agent lineage,
        // not a message parent; neither side reads it.
        val parent = listOf("reply_to_message_id", "parent_message_id")
            .firstNotNullOfOrNull {
                (payload[it] as? String)?.takeIf { s -> s.isNotEmpty() }
            }
        if (!(afterNote || parent in userIds ||
                (messageId != null && messageId in replies) ||
                (parent != null && parent in replies))
        ) {
            lastDecision = "dropped:window-closed" +
                if (parent == null) "(parentless)" else "(foreign-parent)"
            return
        }
        lastDecision = "routed:$name" + when {
            afterNote -> "(after-note)"
            parent in userIds -> "(parent=user)"
            parent != null && parent in replies -> "(parent=reply)"
            else -> "(known-reply)"
        }
        when (name) {
            "agent.status", "task.status" -> onStatus(name, payload, parent)
            "delta.message_start", "delta.text_append",
            "delta.message_done", "message.assistant" ->
                if (messageId != null) onMessage(name, payload, messageId, parent)
                else lastDecision = "dropped:no-message-id"
            else -> lastDecision = "routed:unhandled:$name"
        }
    }

    private fun onStatus(name: String, payload: Map<String, Any?>, parent: String?) {
        val activity = payload["activity_code"] as? String
        val status = payload["status"] as? String
        val messageId = payload["message_id"] as? String
        val parentLinked = parent in userIds || (parent != null && parent in replies)
        // Shared-chat guard (muse_turn.py _status): an explicit
        // foreign parent must not move completion.
        if (parent != null && !parentLinked &&
            !(messageId != null && messageId in replies)
        ) {
            lastDecision = "dropped:status-foreign-parent"
            return
        }
        val terminal = status != null && status in TERMINAL_TASK_STATUSES
        if (name == "task.status" && status != null) taskFinished = terminal
        if (activity != null) {
            busy = activity !in setOf("", "online", "idle") &&
                activity !in TERMINAL_TASK_STATUSES
        } else if (status != null) {
            busy = status !in setOf("", "idle") && !terminal
        }
        lastActivityMs = nowMs()
    }

    private fun onMessage(
        name: String, payload: Map<String, Any?>, messageId: String, parent: String?
    ) {
        if (payload["role"] == "user") return
        val existing = replies[messageId]
        if (existing == null) {
            // Registration: linked parent (ours, a taken reply, or
            // the reply itself — main-chat text deltas name
            // themselves), no parent, or simply inside the open
            // window after our note. The window is the binding;
            // foreign exclusion is events before the note and
            // other sessions, both filtered in route(). An id
            // ignored earlier in the turn auto-registers here too,
            // so a missed/ignored message_start cannot lose the
            // appends or the message_done transcript.
            val linked = parent == null || parent == messageId ||
                parent in userIds || parent in replies
            if (!linked && !afterNote) {
                ignore(messageId)
                lastDecision = "dropped:message-foreign-parent"
                return
            }
            if (messageId in ignored && !afterNote) return
            if (replies.size >= MAX_MESSAGES) return
            ignored.remove(messageId)
            if (name == "delta.text_append" || name == "delta.message_done") {
                lastDecision += "+auto-register"
            }
        }
        val reply = existing ?: Reply().also { replies[messageId] = it }
        when (name) {
            "delta.text_append" -> {
                val delta = payload["text"] as? String
                if (!delta.isNullOrEmpty() && !reply.done) {
                    reply.text = stripControls(reply.text + delta)
                }
            }
            "delta.message_done", "message.assistant" -> {
                val completed = completedText(payload, messageId)
                if (completed != null) {
                    // Keep sandbox refs the streamed deltas
                    // carried if the completion text reduced
                    // them to labels (2026-12-20 device).
                    reply.text = stripControls(
                        withMissingMediaRefs(completed, reply.text))
                }
                if (name == "delta.message_done" ||
                    payload["display_text_ready"] != false
                ) reply.done = true
            }
        }
        if (reply.text.length > MAX_TEXT_CHARS) {
            reply.text = reply.text.substring(0, MAX_TEXT_CHARS)
        }
        lastActivityMs = nowMs()
    }

    /**
     * Completion text: SDK precedence, except a candidate
     * still carrying sandbox://workspace links wins over
     * a label-only display_text (preferredAssistantText).
     */
    private fun completedText(payload: Map<String, Any?>, messageId: String): String? =
        preferredAssistantText(payload, messageId)

    private fun ignore(messageId: String) {
        ignored.remove(messageId)
        ignored.add(messageId)
        while (ignored.size > MAX_IGNORED) ignored.remove(ignored.first())
    }

    /** muse_turn.py complete(): done replies + idle/finished/quiet. */
    fun complete(): Boolean {
        if (!active || !acknowledged || busy) return false
        if (!replies.values.all { it.done }) return false
        return taskFinished || nowMs() - lastActivityMs >= REPLY_QUIET_MS
    }

    /**
     * muse_turn.py settled(): terminal task, every reply done, and
     * the grace period passed (EMPTY_REPLY_GRACE_S with replies,
     * REPLY_QUIET_MS without). Only then may a blank turn end.
     */
    fun settled(): Boolean {
        if (!active || !acknowledged || taskFinished.not() || busy) return false
        if (!replies.values.all { it.done }) return false
        val grace = if (replies.isEmpty()) REPLY_QUIET_MS else EMPTY_GRACE_MS
        return nowMs() - lastActivityMs >= grace
    }

    /**
     * service.py send_and_wait's return condition: settled(), or
     * complete() with reply text in hand. An empty turn stays open
     * for a late reply instead of being discarded on quiet alone.
     */
    fun presentationReady(): Boolean =
        settled() || (replyText().isNotEmpty() && complete())

    /** Bounded wait (send_and_wait deadline): present partial/none. */
    fun timedOut(): Boolean =
        active && acknowledged && nowMs() - turnStartMs >= TURN_TIMEOUT_MS

    /** Compact state for diagnostic logs (no ids, no content). */
    fun debugState(): String =
        "active=$active ack=$acknowledged afterNote=$afterNote " +
            "busy=$busy taskFinished=$taskFinished " +
            "replies=${replies.size} " +
            "done=${replies.values.count { it.done }} " +
            "early=${earlyDisplayed.size} " +
            "textLen=${replyText().length} " +
            "userTextLen=${userText?.length ?: -1} held=${held.size}"

    /** Joined reply text (service.py _reply_text), "" when none. */
    fun replyText(): String =
        replies.values.map { it.text.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n\n")

    /** Early claim: cumulative bubble text + newly spoken diff. */
    data class EarlyReply(val displayText: String, val spokenText: String)

    /**
     * Claim newly done replies for early presentation
     * (record 91; record 95 speaks them at once too).
     * Only while busy: a reply that lands after the
     * agent went idle is the final one and keeps the
     * existing presentation path (quiet grace, then
     * display + TTS together). [EarlyReply.displayText]
     * is cumulative (all early-shown replies joined, so
     * the bubble replaces rather than appends);
     * [EarlyReply.spokenText] is only the replies that
     * changed since the last claim, so each intermediate
     * is read aloud once, when it lands, instead of
     * waiting for the whole turn to end. A done reply
     * whose text is later replaced (message.assistant
     * row after delta.message_done) re-fires with the
     * updated cumulative text and speaks the updated
     * text. Claiming records the snapshot;
     * [finalSpokenText] then excludes unchanged early
     * replies. Turn-end conditions are untouched.
     */
    fun claimEarlyReply(): EarlyReply? {
        if (!active || !acknowledged || !busy || timedOut()) return null
        val changed = mutableListOf<String>()
        for ((id, reply) in replies) {
            if (!reply.done) continue
            val text = reply.text.trim()
            if (text.isEmpty()) continue
            if (earlyDisplayed[id] != text) {
                earlyDisplayed[id] = text
                changed += text
            }
        }
        if (changed.isEmpty()) return null
        val display = replies.keys.mapNotNull { earlyDisplayed[it] }
            .joinToString("\n\n")
        if (display.isEmpty()) return null
        return EarlyReply(display, changed.joinToString("\n\n"))
    }

    /** Cumulative early bubble text only (tests/compat). */
    fun claimEarlyReplyText(): String? = claimEarlyReply()?.displayText

    /**
     * Text to speak at final presentation: the diff
     * since early presentation (replies never shown
     * early, plus early replies whose text changed
     * after the snapshot). Early replies were already
     * spoken when claimed (record 95), so no diff
     * means silence here — re-speaking the last
     * intermediate at turn end was the old record-92
     * fallback and would now double-read it. "" when
     * there is nothing new to speak.
     */
    fun finalSpokenText(): String =
        replies.entries
            .map { (id, reply) -> id to reply.text.trim() }
            .filter { (id, text) ->
                text.isNotEmpty() && earlyDisplayed[id] != text
            }
            .joinToString("\n\n") { it.second }

    /**
     * Out-of-turn presentation: [to_atom]-marked assistant text
     * (StopWatch rule), or every assistant message when
     * speak-all is on (0.13.6). Returns the text with the marker
     * removed, once per message id. A row whose display text is
     * not ready yet is skipped without marking the id, so the
     * finished row still presents.
     */
    /** Accumulate out-of-turn delta text as a media donor. */
    private fun captureStreamedDonor(event: Map<String, Any?>) {
        val name = event["event"] as? String ?: return
        if (name != "delta.text_append" &&
            name != "delta.message_start") return
        @Suppress("UNCHECKED_CAST")
        val payload = event["payload"] as? Map<String, Any?> ?: return
        if (payload["role"] == "user") return
        val messageId = (payload["message_id"] as? String)
            ?: (event["message_id"] as? String)
            ?: (payload["id"] as? String)
            ?: return
        val delta = (payload["text"] as? String)
            ?: (payload["content"] as? String)
            ?: return
        if (delta.isEmpty()) return
        val merged = stripControls(
            (streamedDonors[messageId] ?: "") + delta)
            .take(MAX_TEXT_CHARS)
        streamedDonors.remove(messageId)
        streamedDonors[messageId] = merged
        while (streamedDonors.size > MAX_MESSAGES) {
            streamedDonors.remove(streamedDonors.keys.first())
        }
    }

    private fun outOfTurnPresentation(
        event: Map<String, Any?>, speakAll: Boolean
    ): OutOfTurnPresentation? {
        val name = event["event"] as? String ?: return null
        if (name != "message.assistant" && name != "delta.message_done") return null
        @Suppress("UNCHECKED_CAST")
        val payload = event["payload"] as? Map<String, Any?> ?: return null
        if (payload["role"] == "user") return null
        if (payload["display_text_ready"] == false) return null
        val messageId = (payload["message_id"] as? String)
            ?: (event["message_id"] as? String)
            ?: (payload["id"] as? String)
            ?: return null
        val completed = completedText(payload, messageId) ?: return null
        val donor = streamedDonors[messageId]
        val text = if (donor.isNullOrEmpty()) completed
            else withMissingMediaRefs(completed, donor)
        // Strip only a leading marker: a [to_atom] mentioned in
        // the body is content, not the marker (device photo
        // 2026-12-14: body text went missing).
        var body = stripControls(text).trim()
        if (body.startsWith(TO_ATOM_MARKER)) {
            body = body.removePrefix(TO_ATOM_MARKER).trim()
        }
        if (body.isEmpty()) return null
        val previous = presentedTexts[messageId]
        if (previous != null) {
            // Same id again (record 112): a plain duplicate
            // stays deduped, but an updated row carrying
            // media refs the shown version lacked must
            // re-present, or the chip only ever appears in
            // refetched history. The gate that admitted the
            // first version already decided this message is
            // shown, so no speak-all/marker re-check.
            val shownPaths = MediaRefs.parse(previous).refs
                .map { it.path }.toSet()
            val newRefs = MediaRefs.parse(body).refs
                .any { it.path !in shownPaths }
            if (!newRefs) return null
            markPresented(messageId, body)
            return OutOfTurnPresentation(
                body, spokenDiff(previous, body), updated = true)
        }
        if (!speakAll && !text.contains(TO_ATOM_MARKER)) return null
        markPresented(messageId, body)
        return OutOfTurnPresentation(body, body, updated = false)
    }

    /**
     * Prose in [body] that was not in [previous] (media
     * refs stripped from both): the remainder when the
     * update extends the shown prose, else "" — an update
     * that only adds a chip is shown silently rather than
     * re-reading the whole reply.
     */
    private fun spokenDiff(previous: String, body: String): String {
        val before = MediaRefs.parse(previous).text.trim()
        val parsed = MediaRefs.parse(body)
        val after = parsed.text.trim()
        if (before.isEmpty() || !after.startsWith(before)) return ""
        // A Markdown link leaves its label in the prose;
        // that label is the chip's caption, not new speech.
        val labels = parsed.refs
            .flatMap { listOfNotNull(it.label, it.basename) }
            .toSet()
        return after.removePrefix(before)
            .lines().map { it.trim() }
            .filter { it.isNotEmpty() && it !in labels }
            .joinToString("\n")
    }

    companion object {
        const val TO_ATOM_MARKER = "[to_atom]"
        private const val REPLY_QUIET_MS = 3_000L
        private const val EMPTY_GRACE_MS = 1_000L
        private const val TURN_TIMEOUT_MS = 120_000L
        private const val MAX_HELD_EVENTS = 64
        private const val MAX_MESSAGES = 32
        private const val MAX_IGNORED = 256
        private const val MAX_TEXT_CHARS = 64 * 1024
        private val TERMINAL_TASK_STATUSES = setOf(
            "completed", "failed", "errored", "cancelled", "canceled"
        )
    }
}

/**
 * Send queue (0.15.4): while a turn is in flight, further
 * voice/photo/video/text sends wait FIFO (cap [MAX]) and go
 * out one at a time as each turn ends, instead of being
 * refused. Pure JVM; GadgetRuntime owns the drain policy.
 */
class SendQueue {
    enum class Kind(val labelJa: String) {
        VOICE("ボイスメモ"), TEXT("テキスト"),
        PHOTO("写真"), VIDEO("動画")
    }

    class Item(
        val kind: Kind,
        val bytes: ByteArray? = null,
        val text: String? = null,
        /** Side-chat list request: arm the reply window on send. */
        val sideChatListRequest: Boolean = false,
        /**
         * Chat captured at submit time ("" = main, 0.16.1
         * review #5): a queued item must go to the chat it
         * was composed in, not whichever chat is selected
         * when the queue drains.
         */
        val sessionId: String = "",
        /**
         * Geofence entry this text fired for, when any
         * (record 83 #17): if the queued item is dropped
         * before posting (Wi-Fi died mid-queue, service
         * stop), the runtime re-arms that entry so a
         * once-only reminder is not lost with the queue.
         */
        val geofenceId: String? = null,
        /**
         * Destination pinned by the entry, not by the
         * chat open at compose time (record 148): a
         * geofence fire addressed to its pinned chat.
         * Such an item survives a chat switch in the
         * queue — its destination does not move, and
         * the runtime retargets the subscription to it
         * for that turn when it drains — where an
         * ordinary old-chat item is dropped
         * ([removeOtherChatItems]).
         */
        val fixedChat: Boolean = false
    ) {
        val sizeBytes: Int get() = bytes?.size ?: (text?.length ?: 0)
    }

    private val items = ArrayDeque<Item>()
    val size: Int get() = items.size

    /** False when full; caller refuses with a notice. */
    fun offer(item: Item): Boolean {
        if (items.size >= MAX) return false
        items.addLast(item)
        return true
    }

    fun poll(): Item? = if (items.isEmpty()) null else items.removeFirst()
    fun clear(): Int { val n = items.size; items.clear(); return n }

    /**
     * Drop everything and return what was dropped, so
     * the caller can re-arm geofence-originated items
     * (record 83 #17) instead of losing them silently.
     */
    fun clearItems(): List<Item> {
        val dropped = items.toList()
        items.clear()
        return dropped
    }

    /**
     * Drop every queued item addressed to a chat other
     * than [sessionId] (record 83 low, widening the
     * 0.16.1 #5 list-request-only drop): after a chat
     * switch the subscription points at the new chat,
     * so an old-chat item drained later posts to a chat
     * nobody is subscribed to — its reply never arrives
     * and the queue stalls behind it until the 120 s
     * turn timeout. Returns the dropped items so the
     * caller can re-arm geofence-originated ones.
     *
     * Fixed-destination items ([Item.fixedChat],
     * record 148) are exempt: their chat was pinned by
     * the reminder entry, the switch does not move it,
     * and the runtime retargets the subscription for
     * that turn at drain time, so the reply does
     * arrive. Dropping them would lose (or re-arm) a
     * reminder for a switch that has nothing to do
     * with it.
     */
    fun removeOtherChatItems(sessionId: String): List<Item> {
        val dropped = items.filter {
            it.sessionId != sessionId && !it.fixedChat
        }
        if (dropped.isNotEmpty()) {
            items.removeAll {
                it.sessionId != sessionId && !it.fixedChat
            }
        }
        return dropped
    }

    companion object { const val MAX = 5 }
}

enum class SubmitResult { SENT, QUEUED, REFUSED }

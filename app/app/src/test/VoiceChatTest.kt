package jp.poi.atomgadget

import java.util.Base64
import kotlin.system.exitProcess

/**
 * W3 JVM tests: WAV wrapping, voice-memo payload shape
 * (link_client.py send_voice), and ChatTurnTracker reply routing
 * (muse_turn.py / service.py _ReplyReader, simplified).
 */
private var checks = 0
private var failures = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) {
        failures++
        println("FAIL: $name")
    }
}

private fun wavTests() {
    val pcm = ByteArray(32000) { (it % 251).toByte() } // 1 s
    val wav = VoiceMemo.wrapWav(pcm)
    check("wav size", wav.size == 44 + 32000)
    check("wav RIFF", String(wav, 0, 4, Charsets.US_ASCII) == "RIFF")
    check("wav WAVE", String(wav, 8, 4, Charsets.US_ASCII) == "WAVE")
    fun u32(off: Int) = (wav[off].toInt() and 0xff) or
        ((wav[off + 1].toInt() and 0xff) shl 8) or
        ((wav[off + 2].toInt() and 0xff) shl 16) or
        ((wav[off + 3].toInt() and 0xff) shl 24)
    fun u16(off: Int) = (wav[off].toInt() and 0xff) or ((wav[off + 1].toInt() and 0xff) shl 8)
    check("wav riff size", u32(4) == 36 + 32000)
    check("wav fmt pcm mono", u16(20) == 1 && u16(22) == 1)
    check("wav rate", u32(24) == 16000 && u32(28) == 32000)
    check("wav block/bits", u16(32) == 2 && u16(34) == 16)
    check("wav data tag/size",
        String(wav, 36, 4, Charsets.US_ASCII) == "data" && u32(40) == 32000)
    check("wav payload", wav.copyOfRange(44, wav.size).contentEquals(pcm))
    // Odd trailing byte dropped; 60 s cap stays under 2 MiB.
    check("wav odd byte", VoiceMemo.wrapWav(ByteArray(101)).size == 44 + 100)
    val maxPcm = (VoiceMemo.MAX_RECORD_MS / 1000).toInt() * 16000 * 2
    check("wav cap under limit", 44 + maxPcm <= VoiceMemo.MAX_WAV_BYTES)
}

private fun payloadTests() {
    val wav = VoiceMemo.wrapWav(ByteArray(3200))
    val json = VoiceMemo.payloadJson("gadget-6a7e12", wav)
    val body = MiniJson.parseObject(json)
    check("payload message empty", body["message"] == "")
    check("payload device_id", body["device_id"] == "gadget-6a7e12")
    check("payload modality text", body["output_modality"] == "text")
    check("payload device wearable", body["device"] == "mcu-wearable")
    check("payload no session_id", !body.containsKey("session_id"))
    val items = body["items"] as List<*>
    check("payload one item", items.size == 1)
    val item = items[0] as Map<*, *>
    check("payload item shape",
        item["type"] == "file" && item["mime_type"] == "audio/wav" &&
            item["filename"] == "voice_note.wav")
    val decoded = Base64.getDecoder().decode(item["data_base64"] as String)
    check("payload base64 roundtrip", decoded.contentEquals(wav))
    var refused = false
    try {
        VoiceMemo.payloadJson("gadget-x", ByteArray(VoiceMemo.MAX_WAV_BYTES + 1))
    } catch (e: IllegalArgumentException) {
        refused = true
    }
    check("payload oversize refused", refused)
    // Side chat (0.13.4): session_id only when set.
    val sideId = "123e4567-e89b-12d3-a456-426614174000"
    val sideBody = MiniJson.parseObject(
        VoiceMemo.payloadJson("gadget-6a7e12", wav, sideId))
    check("payload session_id set", sideBody["session_id"] == sideId)
    val emptyBody = MiniJson.parseObject(
        VoiceMemo.payloadJson("gadget-6a7e12", wav, ""))
    check("payload empty session omitted",
        !emptyBody.containsKey("session_id"))
    check("subscribe body main", ChatSubscribe.bodyJson("") == "{}")
    check("subscribe body null main",
        ChatSubscribe.bodyJson(null) == "{}")
    check("subscribe body side",
        MiniJson.parseObject(ChatSubscribe.bodyJson(sideId))["session_id"]
            == sideId)
    check("history path main",
        ChatHistoryFetch.path(48, "") == "/chat/history?limit=48")
    check("history ladder main",
        ChatHistoryFetch.ladderFor(null) == listOf(48, 16, 4) &&
            ChatHistoryFetch.ladderFor("") == listOf(48, 16, 4))
    check("history ladder side",
        ChatHistoryFetch.ladderFor(sideId) == listOf(16, 4, 1))
    check("history path side",
        ChatHistoryFetch.path(16, sideId) ==
            "/chat/history?limit=16&session_id=$sideId")
}

private fun event(
    name: String, payload: Map<String, Any?>, seq: Long? = null
): Map<String, Any?> {
    val e = linkedMapOf<String, Any?>(
        "type" to "event", "event" to name, "payload" to payload
    )
    if (seq != null) e["seq"] = seq.toDouble()
    return e
}

private fun trackerTests() {
    var now = 1_000_000L
    val t = ChatTurnTracker { now }

    // Out of turn: unmarked ignored, [to_atom] presented once.
    val unmarked = event(
        "message.assistant",
        mapOf("message_id" to "a1", "display_text" to "hello"), seq = 1
    )
    check("idle unmarked ignored", t.feed(unmarked) == null)
    val marked = event(
        "message.assistant",
        mapOf("message_id" to "a2", "display_text" to "[to_atom] wake up"), seq = 2
    )
    check("idle marked presented", t.feed(marked) == "wake up")
    check("idle marked dedup by seq", t.feed(marked) == null)

    // Turn: events held before ack, routed after.
    t.beginTurn()
    t.feed(event("message.user", mapOf("message_id" to "u1"), seq = 3))
    t.feed(event(
        "delta.text_append",
        mapOf("message_id" to "r1", "parent_message_id" to "u1", "text" to "こん"),
        seq = 4
    ))
    check("pre-ack not complete", !t.complete())
    val ack = mapOf<String, Any?>(
        "result" to mapOf(
            "message_id" to "u1", "session_id" to "chat-1"
        )
    )
    check("ack binds", t.acknowledge(ack))
    t.feed(event(
        "delta.text_append",
        mapOf("message_id" to "r1", "parent_message_id" to "u1", "text" to "にちは"),
        seq = 5
    ))
    check("streaming not complete", !t.complete())
    t.feed(event(
        "delta.message_done",
        mapOf("message_id" to "r1", "parent_message_id" to "u1",
            "display_text" to "こんにちは！"),
        seq = 6
    ))
    check("done but not quiet yet", !t.complete())
    now += 3_000
    check("quiet completes", t.complete())
    check("reply text final", t.replyText() == "こんにちは！")
    t.endTurn()

    // Foreign parent before our note / other chat never join.
    // (Inside the open window the window itself binds the reply;
    // see the 0.9.1 device-sequence test below.)
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u2", "session_id" to "chat-1")))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "x1", "parent_message_id" to "someone-else",
            "display_text" to "foreign"),
        seq = 7
    ))
    check("foreign before note dropped",
        t.lastDecision == "dropped:window-closed(foreign-parent)" &&
            t.replyText() == "")
    t.feed(event("message.user", mapOf("message_id" to "u2"), seq = 8))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "x2", "session_id" to "other-chat",
            "display_text" to "elsewhere"),
        seq = 9
    ))
    t.feed(event(
        "task.status",
        mapOf("status" to "completed", "parent_message_id" to "u2"),
        seq = 10
    ))
    check("foreign excluded, task completes", t.complete() && t.replyText() == "")
    t.endTurn()

    // message.user of another message closes the answer window;
    // parent-linked replies still count (service.py _route).
    t.beginTurn()
    t.acknowledge(mapOf("message_id" to "u3"))
    t.feed(event("message.user", mapOf("message_id" to "u3"), seq = 11))
    t.feed(event("message.user", mapOf("message_id" to "u-other"), seq = 12))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r3", "display_text" to "parentless late"),
        seq = 13
    ))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r4", "reply_to_message_id" to "u3",
            "display_text" to "linked reply"),
        seq = 14
    ))
    now += 3_000
    check("window routing", t.complete() && t.replyText() == "linked reply")
    t.endTurn()

    // Busy blocks completion until idle.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf("message_id" to "u4")))
    t.feed(event("message.user", mapOf("message_id" to "u4"), seq = 15))
    t.feed(event(
        "agent.status",
        mapOf("activity_code" to "thinking", "parent_message_id" to "u4"),
        seq = 16
    ))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r5", "parent_message_id" to "u4",
            "display_text" to "answer"),
        seq = 17
    ))
    now += 10_000
    check("busy blocks complete", !t.complete())
    t.feed(event(
        "agent.status",
        mapOf("activity_code" to "idle", "parent_message_id" to "u4"),
        seq = 18
    ))
    now += 3_000 // quiet after the idle status (complete() rule)
    check("idle completes", t.complete() && t.replyText() == "answer")
    t.endTurn()

    // Control characters stripped from reply text.
    check("strip controls", stripControls("a\u0007b\tc\nd") == "ab\tc\nd")

    // 0.9.0 regression: empty turn must not end on quiet alone;
    // a late reply (generated after >3 s) is still captured.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u5", "session_id" to "chat-1")))
    t.feed(event("message.user", mapOf("message_id" to "u5"), seq = 19))
    check("window open decision",
        t.lastDecision == "message.user:match(window-open)")
    now += 10_000
    check("empty quiet completes (reference)", t.complete())
    check("empty turn not presentation-ready", !t.presentationReady())
    check("empty turn not settled", !t.settled())
    check("empty turn not timed out", !t.timedOut())
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r6", "display_text" to "late answer"),
        seq = 20
    ))
    check("late parentless reply routed",
        t.lastDecision == "routed:message.assistant(after-note)")
    now += 3_000
    check("late reply presentation-ready",
        t.presentationReady() && t.replyText() == "late answer")
    t.endTurn()

    // Blank answer ends only on settled(): terminal task + quiet.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf("message_id" to "u6")))
    t.feed(event("message.user", mapOf("message_id" to "u6"), seq = 21))
    t.feed(event(
        "task.status",
        mapOf("status" to "completed", "parent_message_id" to "u6"),
        seq = 22
    ))
    check("settled needs grace", !t.settled() && !t.presentationReady())
    now += 3_000
    check("blank settled presents", t.settled() && t.presentationReady() &&
        t.replyText() == "")
    t.endTurn()

    // Bounded wait: no events at all -> timeout, not quiet-discard.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf("message_id" to "u7")))
    now += 119_000
    check("before deadline held", !t.timedOut() && !t.presentationReady())
    now += 1_000
    check("deadline times out", t.timedOut())
    t.endTurn()

    // Diagnostics: dropped events name their reason.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u8", "session_id" to "chat-1")))
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r7", "session_id" to "other",
            "display_text" to "elsewhere"),
        seq = 23
    ))
    check("decision other-session", t.lastDecision == "dropped:other-session")
    t.feed(event(
        "message.assistant",
        mapOf("message_id" to "r8", "display_text" to "parentless"),
        seq = 24
    ))
    check("decision window-closed parentless",
        t.lastDecision == "dropped:window-closed(parentless)")
    check("debug state shape", t.debugState().contains("afterNote=false"))
    t.endTurn()

    // 0.9.1 device sequence (2026-12-13 18:48): message_start
    // carries reply_to_message_id="" (parentLen=0) plus
    // parent_agent_id, no parent_message_id; appends name the
    // reply itself in parent_message_id; message_done carries a
    // transcript. Empty parent must register, not foreign-drop.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u9", "reply_to_message_id" to "u9",
        "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u9", "session_id" to "chat-1"), seq = 25))
    t.feed(event("agent.status",
        mapOf("activity_code" to "thinking", "session_id" to "chat-1"),
        seq = 26))
    t.feed(event("delta.message_start", mapOf(
        "message_id" to "r9", "reply_to_message_id" to "",
        "parent_agent_id" to "agent-1", "agent_id" to "agent-1",
        "session_id" to "chat-1", "is_thread" to false), seq = 27))
    check("empty-parent message_start registers",
        t.lastDecision == "routed:delta.message_start(after-note)" &&
            t.debugState().contains("replies=1"))
    t.feed(event("delta.text_append", mapOf(
        "message_id" to "r9", "parent_message_id" to "r9",
        "reply_to_message_id" to "", "session_id" to "chat-1",
        "text" to "答え"), seq = 28))
    t.feed(event("delta.text_append", mapOf(
        "message_id" to "r9", "parent_message_id" to "r9",
        "reply_to_message_id" to "", "session_id" to "chat-1",
        "text" to "です"), seq = 29))
    check("appends accumulate", t.replyText() == "答えです")
    t.feed(event("delta.message_done", mapOf(
        "message_id" to "r9", "status" to "completed",
        "session_id" to "chat-1",
        "transcript" to mapOf("messages" to listOf(mapOf(
            "id" to "r9", "role" to "assistant",
            "content" to listOf(mapOf(
                "type" to "text", "text" to "答えです。")))))), seq = 30))
    t.feed(event("task.status",
        mapOf("status" to "completed", "session_id" to "chat-1"), seq = 31))
    t.feed(event("agent.status",
        mapOf("activity_code" to "idle", "session_id" to "chat-1"), seq = 32))
    now += 3_000
    check("device sequence presentation-ready",
        t.presentationReady() && t.replyText() == "答えです。")
    t.endTurn()

    // Belt and braces: no message_start at all — appends and a
    // transcript-only message_done auto-register inside the window.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u10", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u10", "session_id" to "chat-1"), seq = 33))
    t.feed(event("delta.text_append", mapOf(
        "message_id" to "r10", "parent_message_id" to "r10",
        "reply_to_message_id" to "", "session_id" to "chat-1",
        "text" to "途中"), seq = 34))
    check("append auto-registers",
        t.lastDecision.endsWith("+auto-register") && t.replyText() == "途中")
    t.feed(event("delta.message_done", mapOf(
        "message_id" to "r11", "status" to "completed",
        "session_id" to "chat-1",
        "transcript" to mapOf("messages" to listOf(mapOf(
            "id" to "other-id", "role" to "assistant",
            "content" to listOf(mapOf(
                "type" to "text", "text" to "最終テキスト")))))), seq = 35))
    check("message_done auto-registers with transcript",
        t.lastDecision.endsWith("+auto-register") &&
            t.replyText().contains("最終テキスト"))
    t.feed(event("delta.message_done", mapOf(
        "message_id" to "r10", "status" to "completed",
        "session_id" to "chat-1", "display_text" to "途中です"), seq = 36))
    t.feed(event("task.status",
        mapOf("status" to "completed", "session_id" to "chat-1"), seq = 37))
    now += 3_000
    check("auto-registered turn presentation-ready", t.presentationReady())
    t.endTurn()

    // Ack without ids refuses to bind.
    t.beginTurn()
    check("ack without id refused", !t.acknowledge(mapOf("result" to emptyMap<String, Any?>())))
    t.endTurn()
}

private fun stripControlsTests() {
    // Review #8: valid surrogate pairs (emoji) survive; lone
    // surrogates and C0/C1 controls drop; tab/newline stay.
    check("strip: emoji pair kept",
        stripControls("a\uD83D\uDE00b") == "a\uD83D\uDE00b")
    check("strip: lone high surrogate dropped",
        stripControls("a\uD83Db") == "ab")
    check("strip: lone low surrogate dropped",
        stripControls("a\uDE00b") == "ab")
    check("strip: controls dropped, tab/newline kept",
        stripControls("a\u0001\u007fb\tc\nd") == "ab\tc\nd")
    check("strip: japanese untouched",
        stripControls("こんにちは") == "こんにちは")
}

private fun pendingRequestTests() {
    // Review #12: response body accumulation is capped.
    val pending = WifiSession.PendingRequest()
    val chunk = ByteArray(600 * 1024) { 0x61 }
    pending.onFrame(NoiseEnvelope.BodyChunk(1, chunk, false))
    check("pending: under cap not overflow", !pending.overflow)
    pending.onFrame(NoiseEnvelope.BodyChunk(1, chunk, false))
    check("pending: over cap overflows", pending.overflow)
    check("pending: overflow completes wait", pending.await(0))
    val ok = WifiSession.PendingRequest()
    ok.onFrame(NoiseEnvelope.Response(1, 200, emptyList(), "ok".toByteArray(), true))
    check("pending: normal response", ok.status == 200 && ok.bodyText() == "ok" && !ok.overflow)
}

private fun levelTests() {
    val st = LevelStats()
    check("level: empty summary",
        st.peak == 0 && st.rms == 0 && st.silentPct == 0)
    // Silent chunk (all zeros).
    check("level: silent chunk peak",
        st.add(ShortArray(160), 160) == 0)
    check("level: silent counted", st.silentChunks == 1)
    // Constant 10000: peak 10000, rms of both chunks combined.
    val loud = ShortArray(160) { 10000 }
    check("level: loud chunk peak", st.add(loud, 160) == 10000)
    check("level: peak kept", st.peak == 10000)
    check("level: rms", st.rms in 7000..7200)
    check("level: silent pct", st.silentPct == 50)
    // Clipping + negative peak.
    val clip = shortArrayOf(32767, -32768, 100, -100)
    check("level: clip chunk peak", st.add(clip, 4) == 32768)
    check("level: clipped counted", st.clippedSamples == 2L)
    check("level: summary shape",
        st.summary().contains("peak=32768") &&
            st.summary().contains("clipped=2"))
    // Partial count respected.
    val part = LevelStats()
    part.add(shortArrayOf(5, 30000), 1)
    check("level: partial count", part.peak == 5 && part.samples == 1L)
    // Meter scale: -60 dBFS floor, full scale top, monotonic.
    check("meter: zero", LevelStats.meterFraction(0) == 0f)
    check("meter: full", LevelStats.meterFraction(32767) > 0.99f)
    check("meter: quiet visible",
        LevelStats.meterFraction(256) in 0.2f..0.35f)
    check("meter: monotonic",
        LevelStats.meterFraction(1000) < LevelStats.meterFraction(10000))
}

private fun userUtteranceTests() {
    // Extraction precedence (terminal_chat.py LiveUsers):
    // display_text > content > text.
    check("utterance: display_text wins",
        userUtteranceText(mapOf(
            "display_text" to "表示", "content" to "内容",
            "text" to "本文")) == "表示")
    check("utterance: content fallback",
        userUtteranceText(mapOf(
            "content" to "内容", "text" to "本文")) == "内容")
    check("utterance: text fallback",
        userUtteranceText(mapOf("text" to "本文")) == "本文")
    check("utterance: none absent",
        userUtteranceText(mapOf("message_id" to "u")) == null)
    // Voice-note row shape (ESP32 muse_chat_link.c): transcript
    // plus attachment suffix; placeholder before transcription.
    check("utterance: attachment suffix stripped",
        userUtteranceText(mapOf(
            "display_text" to "こんにちは\n[file:audio/wav note]")) ==
            "こんにちは")
    check("utterance: placeholder is none",
        userUtteranceText(mapOf("display_text" to "[Voice note]")) == null)
    check("utterance: attachment only is none",
        userUtteranceText(mapOf(
            "display_text" to "[file:audio/wav note]")) == null)
    check("utterance: not-ready waits",
        userUtteranceText(mapOf(
            "display_text" to "まだ", "display_text_ready" to false)) == null)
    check("utterance: controls stripped, trimmed",
        userUtteranceText(mapOf(
            "display_text" to "  a\u0007b  ")) == "ab")
    // Structured transcript fallback: role=user items only.
    check("utterance: transcript fallback",
        userUtteranceText(mapOf(
            "transcript" to mapOf("messages" to listOf(
                mapOf("id" to "u1", "role" to "user",
                    "content" to listOf(mapOf(
                        "type" to "text", "text" to "質問です"))),
                mapOf("id" to "r1", "role" to "assistant",
                    "content" to listOf(mapOf(
                        "type" to "text", "text" to "答えです")))
            ))), "u1") == "質問です")

    // Tracker capture: own message.user only; a placeholder row
    // first, then the transcript row replaces it; another
    // message's row never overwrites.
    var now = 2_000_000L
    val t = ChatTurnTracker { now }
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u20", "session_id" to "chat-1")))
    t.feed(event("message.user", mapOf(
        "message_id" to "u20", "session_id" to "chat-1",
        "display_text" to "[Voice note]"), seq = 101))
    check("utterance: placeholder not captured", t.userText == null)
    t.feed(event("message.user", mapOf(
        "message_id" to "u20", "session_id" to "chat-1",
        "display_text" to "今日の天気は？\n[file:audio/wav note]"),
        seq = 102))
    check("utterance: transcript captured",
        t.userText == "今日の天気は？")
    t.feed(event("message.user", mapOf(
        "message_id" to "u-other", "session_id" to "chat-1",
        "display_text" to "他人の発話"), seq = 103))
    check("utterance: foreign row ignored",
        t.userText == "今日の天気は？")
    check("utterance: debug len only",
        t.debugState().contains("userTextLen=7"))
    t.endTurn()
    t.beginTurn()
    check("utterance: reset on begin", t.userText == null)
    // Pre-ack held row is captured once ack binds the turn.
    t.feed(event("message.user", mapOf(
        "message_id" to "u21", "display_text" to "先行発話"), seq = 104))
    t.acknowledge(mapOf("result" to mapOf("message_id" to "u21")))
    check("utterance: held row captured", t.userText == "先行発話")
    t.endTurn()
}

private fun historyFetchTests() {
    // SDK shape: {ok, result:{chat_events:[{role, display_text,
    // event_name, message_id}], has_more}} (muse_apps_chat.c).
    fun entry(
        role: String, id: String, text: String,
        extra: Map<String, Any?> = emptyMap()
    ): Map<String, Any?> = mapOf(
        "role" to role, "message_id" to id,
        "event_name" to "message.$role", "display_text" to text
    ) + extra
    fun response(events: List<Any?>): Map<String, Any?> = mapOf(
        "ok" to true,
        "result" to mapOf("chat_events" to events, "has_more" to true)
    )

    val turns = ChatHistoryFetch.parseTurns(response(listOf(
        entry("user", "u1", "天気は？\n[file:audio/wav note]"),
        entry("assistant", "r1", "晴れです"),
        entry("user", "u2", "ありがとう"),
        entry("assistant", "r2", "どういたしまして")
    )))
    check("history: paired turns", turns.size == 2 &&
        turns[0].userText == "天気は？" && turns[0].reply == "晴れです" &&
        turns[1].userText == "ありがとう" &&
        turns[1].reply == "どういたしまして")
    check("history: no timestamp is 0", turns.all { it.timestampMs == 0L })
    check("history: entry count",
        ChatHistoryFetch.entryCount(response(listOf(
            entry("user", "u1", "x")))) == 1)
    check("history: malformed count",
        ChatHistoryFetch.entryCount(emptyMap()) == -1 &&
            ChatHistoryFetch.parseTurns(emptyMap()).isEmpty())

    // Dedup by id: transcript update replaces placeholder in
    // place, pairing position kept.
    val updated = ChatHistoryFetch.parseTurns(response(listOf(
        entry("user", "u1", "[Voice note]"),
        entry("assistant", "r1", "答え"),
        entry("user", "u1", "質問\n[file:audio/wav note]")
    )))
    check("history: dedup transcript update", updated.size == 1 &&
        updated[0].userText == "質問" && updated[0].reply == "答え")

    // Non-message rows, not-ready rows, bare attachments skip;
    // assistant without user and trailing user still show.
    val mixed = ChatHistoryFetch.parseTurns(response(listOf(
        mapOf("event_name" to "agent.status", "role" to "system",
            "message_id" to "s1", "display_text" to "thinking"),
        entry("assistant", "r0", "先行返信"),
        entry("user", "u9", "[file:audio/wav note]"),
        entry("assistant", "r9", "下書き",
            mapOf("display_text_ready" to false)),
        entry("user", "u10", "最後の質問")
    )))
    check("history: mixed rows", mixed.size == 2 &&
        mixed[0].userText == null && mixed[0].reply == "先行返信" &&
        mixed[1].userText == "最後の質問" && mixed[1].reply == "")

    // Cap at 16 turns, newest kept.
    val many = mutableListOf<Any?>()
    for (i in 1..20) {
        many.add(entry("user", "u$i", "q$i"))
        many.add(entry("assistant", "r$i", "a$i"))
    }
    val capped = ChatHistoryFetch.parseTurns(response(many))
    check("history: capped 16 newest", capped.size == 16 &&
        capped.first().reply == "a5" && capped.last().reply == "a20")

    // Numeric timestamp fields when present.
    val stamped = ChatHistoryFetch.parseTurns(response(listOf(
        entry("user", "u1", "q", mapOf("timestamp_ms" to 123456789.0)),
        entry("assistant", "r1", "a")
    )))
    check("history: timestamp carried",
        stamped.size == 1 && stamped[0].timestampMs == 123456789L)

    // Embed tokens stripped from fetched history too, like the
    // live bubble (0.13.10, review #4); a token-only reply
    // drops out entirely.
    val token = "[[hatch_widget:widget-02f04574-749a-472c-8cf4-2787c7e18b23]]"
    val widget = ChatHistoryFetch.parseTurns(response(listOf(
        entry("assistant", "w1", "選んでください。\n\n$token"),
        entry("assistant", "w2", token)
    )))
    check("history: widget token stripped",
        widget.size == 1 && widget[0].reply == "選んでください。")
}

private fun speakAllTests() {
    // Speak-all on (0.13.6): every out-of-turn assistant message
    // presents once; marker stripped; user rows never present.
    var all = true
    val t = ChatTurnTracker(speakAll = { all })
    check("speak-all unmarked presented", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s1", "display_text" to "push完了しました"),
        seq = 1
    )) == "push完了しました")
    check("speak-all dedup by id", t.feed(event(
        "delta.message_done",
        mapOf("message_id" to "s1", "display_text" to "push完了しました"),
        seq = 2
    )) == null)
    check("speak-all marker stripped", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s2", "display_text" to "[to_atom] 起きて"),
        seq = 3
    )) == "起きて")
    check("speak-all user row ignored", t.feed(event(
        "message.user",
        mapOf("message_id" to "s3", "role" to "user",
            "display_text" to "質問"),
        seq = 4
    )) == null)
    // Not-ready row skipped without burning the id.
    check("speak-all not-ready skipped", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s4", "display_text" to "下書き",
            "display_text_ready" to false),
        seq = 5
    )) == null)
    check("speak-all ready row presents", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s4", "display_text" to "完成"),
        seq = 6
    )) == "完成")
    // Toggling off live: back to [to_atom]-only.
    all = false
    check("speak-all off unmarked ignored", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s5", "display_text" to "通常返信"),
        seq = 7
    )) == null)
    check("speak-all off marked still presents", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s6", "display_text" to "[to_atom] 印付き"),
        seq = 8
    )) == "印付き")
    // Only a leading marker is stripped; one mentioned in the
    // body is content and stays (device photo 2026-12-14).
    check("body marker kept, leading stripped", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s7",
            "display_text" to "[to_atom] 本文中の [to_atom] は残る"),
        seq = 9
    )) == "本文中の [to_atom] は残る")
    all = true
    check("speak-all body marker kept", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s8",
            "display_text" to "[to_atom] の説明です"),
        seq = 10
    )) == "の説明です")
    check("speak-all mid-body marker untouched", t.feed(event(
        "message.assistant",
        mapOf("message_id" to "s9",
            "display_text" to "印は [to_atom] です"),
        seq = 11
    )) == "印は [to_atom] です")

    // Own-turn reply already presented/spoken is not repeated
    // when its row lands after the turn ended.
    all = true
    var now = 2_000_000L
    val t2 = ChatTurnTracker(speakAll = { true }) { now }
    t2.beginTurn()
    check("own-turn ack", t2.acknowledge(mapOf<String, Any?>(
        "result" to mapOf("message_id" to "u1", "session_id" to "chat-1")
    )))
    t2.feed(event("message.user", mapOf("message_id" to "u1"), seq = 1))
    t2.feed(event(
        "delta.message_done",
        mapOf("message_id" to "r1", "parent_message_id" to "u1",
            "display_text" to "自分の返信"),
        seq = 2
    ))
    now += 3_000
    check("own-turn reply ready", t2.replyText() == "自分の返信")
    t2.endTurn()
    check("own-turn duplicate not re-presented", t2.feed(event(
        "message.assistant",
        mapOf("message_id" to "r1", "display_text" to "自分の返信"),
        seq = 3
    )) == null)
    check("later out-of-turn still presents", t2.feed(event(
        "message.assistant",
        mapOf("message_id" to "r2", "display_text" to "次の返信"),
        seq = 4
    )) == "次の返信")

    // Stream restart (reconnect / side-chat switch, 0.13.10
    // review #2): seq numbering restarts low, so without a
    // reset the new stream's replies drop as seq duplicates.
    val t3 = ChatTurnTracker(speakAll = { true })
    check("seq high-water presents", t3.feed(event(
        "message.assistant",
        mapOf("message_id" to "a1", "display_text" to "メインの返信"),
        seq = 5000
    )) == "メインの返信")
    check("seq restart dropped before reset", t3.feed(event(
        "message.assistant",
        mapOf("message_id" to "b1", "display_text" to "サイドの返信"),
        seq = 3
    )) == null)
    t3.resetStreamSeq()
    check("seq restart presents after reset", t3.feed(event(
        "message.assistant",
        mapOf("message_id" to "b1", "display_text" to "サイドの返信"),
        seq = 3
    )) == "サイドの返信")
    // Presented-id dedup survives the reset: the same message
    // re-delivered on the new stream does not present twice.
    t3.resetStreamSeq()
    check("presented id still deduped after reset", t3.feed(event(
        "message.assistant",
        mapOf("message_id" to "b1", "display_text" to "サイドの返信"),
        seq = 3
    )) == null)
    // Non-row seq resets too.
    val t4 = ChatTurnTracker(speakAll = { true })
    t4.feed(event(
        "delta.message_done",
        mapOf("message_id" to "d1", "display_text" to "一件目"),
        seq = 900
    ))
    t4.resetStreamSeq()
    check("delta seq restart presents after reset", t4.feed(event(
        "delta.message_done",
        mapOf("message_id" to "d2", "display_text" to "二件目"),
        seq = 2
    )) == "二件目")
}

private fun spokenTextTests() {
    val token = "[[hatch_widget:widget-02f04574-749a-472c-8cf4-2787c7e18b23]]"
    check("display strips widget token",
        SpokenText.displayText("選んでください。\n\n$token") ==
            "選んでください。")
    check("display widget-only empty",
        SpokenText.displayText(token) == "")
    check("display keeps markdown",
        SpokenText.displayText("**太字** $token") == "**太字**")
    check("spoken strips widget token",
        SpokenText.format("完了。$token") == "完了。")
    check("spoken sandbox link keeps label",
        SpokenText.format(
            "[記録](sandbox://workspace/atom-gadget/38-UI-REDESIGN.md)を見て"
        ) == "記録を見て")
    check("spoken bare sandbox url dropped",
        SpokenText.format("ファイル sandbox://workspace/a/b.md です") ==
            "ファイル です")
    check("spoken bare url dropped",
        SpokenText.format("詳細 https://example.com/x?y=1 です") ==
            "詳細 です")
    check("spoken markdown link keeps label",
        SpokenText.format("[公式](https://example.com) を参照") ==
            "公式 を参照")
    check("spoken markdown stripped",
        SpokenText.format(
            "# 見出し\n- **太字**と`コード`\n> 引用\n1. 番号"
        ) == "見出し\n太字とコード\n引用\n番号")
    check("spoken code fence dropped",
        SpokenText.format("前\n```kotlin\nval x = 1\n```\n後") ==
            "前\nval x = 1\n後")
    val long = "あ".repeat(600)
    val capped = SpokenText.format(long)
    check("spoken capped 500 + tail",
        capped == "あ".repeat(500) + "。以下省略")
    check("spoken under cap untouched",
        SpokenText.format("短い返信。") == "短い返信。")
    // Single "_" is emphasis only at a word edge (0.13.10):
    // identifiers keep underscores, _強調_ still strips.
    check("spoken identifier underscore kept",
        SpokenText.format("foo_bar を開く") == "foo_bar を開く")
    check("spoken underscore emphasis stripped",
        SpokenText.format("_強調_ です") == "強調 です")
    check("spoken wrapped identifier",
        SpokenText.format("_foo_bar_ です") == "foo_bar です")
    check("spoken double underscore stripped",
        SpokenText.format("__太字__です") == "太字です")
}

private fun speechQueueTests() {
    fun item(id: String) = SpeechQueue.Item(id, "text-$id")
    val q = SpeechQueue(maxWaiting = 3)
    check("queue idle at start", q.isIdle() && q.next() == null)
    check("queue enqueue no drop", q.enqueue(item("a")) == null)
    q.enqueue(item("b")); q.enqueue(item("c"))
    check("queue waiting counts", q.waitingCount() == 3)
    val dropped = q.enqueue(item("d"))
    check("queue drops oldest beyond cap", dropped?.id == "a")
    check("queue cap holds", q.waitingCount() == 3)
    check("queue next takes head", q.next()?.id == "b")
    check("queue busy blocks next", q.next() == null)
    check("queue active id", q.activeId() == "b" && !q.isIdle())
    check("queue stale finish ignored", !q.finish("a"))
    check("queue finish active", q.finish("b"))
    check("queue advances in order", q.next()?.id == "c")
    q.finish("c")
    check("queue last in order", q.next()?.id == "d")
    q.finish("d")
    check("queue drains to idle", q.isIdle())
    // Interrupt: clear drops active + waiting, count reported.
    q.enqueue(item("e")); q.enqueue(item("f")); q.next()
    check("queue clear count", q.clear() == 2)
    check("queue clear idle", q.isIdle() && q.next() == null)
    check("queue clear empty", q.clear() == 0)
    // Default cap is the production 5 waiting.
    val prod = SpeechQueue()
    repeat(5) { prod.enqueue(item("p$it")) }
    check("queue default cap 5", prod.enqueue(item("p5"))?.id == "p0")

    // Forced (alarm) items, record 83 #13-2: TTS-off
    // drops keep them, alarm stop drops only them, and
    // the cap evicts replies before a forced item.
    fun forced(id: String) =
        SpeechQueue.Item(id, "text-$id", forced = true)
    val fq = SpeechQueue(maxWaiting = 3)
    fq.enqueue(forced("alarm"))
    fq.enqueue(item("r1")); fq.enqueue(item("r2"))
    check("queue cap evicts reply before forced",
        fq.enqueue(item("r3"))?.id == "r1")
    val offDrop = fq.dropNonForced()
    check("queue TTS-off drop keeps forced",
        offDrop.dropped == 2 && !offDrop.activeDropped &&
            fq.next()?.id == "alarm")
    fq.enqueue(item("r4"))
    val stopDrop = fq.dropForced()
    check("queue alarm-stop drop only forced",
        stopDrop.dropped == 1 && stopDrop.activeDropped &&
            fq.next()?.id == "r4")
    fq.finish("r4")
    // Active non-forced dropped, waiting forced survives
    // to be pumped next; waiting forced dropped while a
    // reply is active leaves the reply running.
    fq.enqueue(item("r5")); fq.enqueue(forced("alarm2"))
    fq.next()
    val initDrop = fq.dropNonForced()
    check("queue drop active reply keeps forced waiting",
        initDrop.dropped == 1 && initDrop.activeDropped &&
            fq.next()?.id == "alarm2")
    fq.enqueue(item("r6"))
    val keepActive = fq.dropNonForced()
    check("queue drop keeps active forced",
        keepActive.dropped == 1 && !keepActive.activeDropped &&
            fq.activeId() == "alarm2")
    fq.finish("alarm2")
    fq.enqueue(item("r7")); fq.enqueue(forced("alarm3"))
    fq.next()
    val keepReply = fq.dropForced()
    check("queue drop forced waiting keeps active reply",
        keepReply.dropped == 1 && !keepReply.activeDropped &&
            fq.activeId() == "r7")
    check("queue selective drop empty",
        SpeechQueue().dropForced() ==
            SpeechQueue.Drop(0, false))
}

fun sendQueueTests() {
    val q = SendQueue()
    check("sendq empty poll", q.poll() == null)
    check("sendq offer voice", q.offer(
        SendQueue.Item(SendQueue.Kind.VOICE, bytes = ByteArray(10))))
    check("sendq offer photo", q.offer(
        SendQueue.Item(SendQueue.Kind.PHOTO, bytes = ByteArray(20))))
    check("sendq size 2", q.size == 2)
    check("sendq fifo voice first", q.poll()?.kind == SendQueue.Kind.VOICE)
    check("sendq fifo photo next", q.poll()?.sizeBytes == 20)
    repeat(SendQueue.MAX) {
        q.offer(SendQueue.Item(SendQueue.Kind.TEXT, text = "x"))
    }
    check("sendq cap refuses", !q.offer(
        SendQueue.Item(SendQueue.Kind.VIDEO, bytes = ByteArray(1))))
    check("sendq clear count", q.clear() == SendQueue.MAX && q.size == 0)
    // Submit-time chat is pinned on the item (0.16.1 #5).
    val pinned = SendQueue()
    pinned.offer(SendQueue.Item(
        SendQueue.Kind.PHOTO, bytes = ByteArray(1),
        sessionId = "chat-a"))
    pinned.offer(SendQueue.Item(
        SendQueue.Kind.TEXT, text = "list",
        sideChatListRequest = true, sessionId = "chat-a"))
    pinned.offer(SendQueue.Item(
        SendQueue.Kind.VOICE, bytes = ByteArray(1),
        sessionId = "chat-b"))
    // Chat switch drops ALL old-chat queued items
    // (record 83 low), list request included; the
    // new chat's item stays.
    val droppedSwitch = pinned.removeOtherChatItems("chat-b")
    check("sendq drop other-chat on switch",
        droppedSwitch.size == 2 && pinned.size == 1)
    check("sendq new-chat item kept",
        pinned.poll()?.sessionId == "chat-b")
    check("sendq drop none left",
        pinned.removeOtherChatItems("chat-b").isEmpty())
    // Dropped items come back for geofence re-arm
    // (record 83 #17), geofenceId intact.
    val geo = SendQueue()
    geo.offer(SendQueue.Item(
        SendQueue.Kind.TEXT, text = "area",
        geofenceId = "g1"))
    geo.offer(SendQueue.Item(
        SendQueue.Kind.TEXT, text = "plain"))
    val droppedItems = geo.clearItems()
    check("sendq clearItems returns dropped",
        droppedItems.size == 2 && geo.size == 0 &&
            droppedItems[0].geofenceId == "g1" &&
            droppedItems[1].geofenceId == null)
    check("sendq clearItems empty",
        geo.clearItems().isEmpty())
}


private fun earlyReplyTests() {
    // Records 91/95: intermediate reply done while busy
    // is claimed for early bubble display and spoken at
    // once (spokenText = newly claimed diff only); TTS
    // at final presentation is the remaining diff only.
    var now = 2_000_000L
    val t = ChatTurnTracker { now }
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u1", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u1", "session_id" to "chat-1"), seq = 1))
    t.feed(event("agent.status", mapOf(
        "activity_code" to "waiting_for_subagents",
        "session_id" to "chat-1"), seq = 2))
    // Partial (not done) reply is never claimed early.
    t.feed(event("delta.text_append", mapOf(
        "message_id" to "r1", "parent_message_id" to "u1",
        "session_id" to "chat-1", "text" to "実装"), seq = 3))
    check("early: partial not claimed", t.claimEarlyReplyText() == null)
    t.feed(event("delta.message_done", mapOf(
        "message_id" to "r1", "parent_message_id" to "u1",
        "session_id" to "chat-1", "display_text" to "実装してるよ"), seq = 4))
    val firstEarly = t.claimEarlyReply()
    check("early: intermediate claimed while busy",
        firstEarly?.displayText == "実装してるよ")
    check("early: intermediate spoken at claim",
        firstEarly?.spokenText == "実装してるよ")
    check("early: second claim empty", t.claimEarlyReplyText() == null)
    check("early: turn not complete while busy", !t.complete())
    // Second intermediate: cumulative bubble text.
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r2", "parent_message_id" to "u1",
        "session_id" to "chat-1", "display_text" to "もう少し待って"), seq = 5))
    val secondEarly = t.claimEarlyReply()
    check("early: cumulative intermediates",
        secondEarly?.displayText == "実装してるよ\n\nもう少し待って")
    check("early: only new intermediate spoken",
        secondEarly?.spokenText == "もう少し待って")
    // Final reply lands after idle: not claimed early,
    // and it alone is the spoken diff.
    t.feed(event("agent.status", mapOf(
        "activity_code" to "idle", "session_id" to "chat-1"), seq = 6))
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r3", "parent_message_id" to "u1",
        "session_id" to "chat-1", "display_text" to "完了したよ"), seq = 7))
    check("early: final after idle not claimed",
        t.claimEarlyReplyText() == null)
    check("early: spoken diff is final only",
        t.finalSpokenText() == "完了したよ")
    check("early: full reply text kept",
        t.replyText() == "実装してるよ\n\nもう少し待って\n\n完了したよ")
    now += 3_000
    check("early: turn still completes normally", t.complete())
    t.endTurn()

    // No final follows: the early reply was already
    // spoken at claim, so final presentation is silent
    // (no double-read of the last intermediate).
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u2", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u2", "session_id" to "chat-1"), seq = 8))
    t.feed(event("agent.status", mapOf(
        "activity_code" to "thinking",
        "session_id" to "chat-1"), seq = 9))
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r4", "parent_message_id" to "u2",
        "session_id" to "chat-1", "display_text" to "答えだよ"), seq = 10))
    check("early: sole reply claimed while busy",
        t.claimEarlyReplyText() == "答えだよ")
    t.feed(event("agent.status", mapOf(
        "activity_code" to "idle", "session_id" to "chat-1"), seq = 11))
    check("early: sole early reply not re-spoken at final",
        t.finalSpokenText() == "")
    t.endTurn()

    // Not busy: no early claim, full text spoken (the
    // pre-record-91 behavior for ordinary turns).
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u3", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u3", "session_id" to "chat-1"), seq = 12))
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r5", "parent_message_id" to "u3",
        "session_id" to "chat-1", "display_text" to "通常の返信"), seq = 13))
    check("early: idle reply not claimed",
        t.claimEarlyReplyText() == null)
    check("early: idle reply spoken in full",
        t.finalSpokenText() == "通常の返信")
    t.endTurn()

    // Text replaced after early display re-fires the
    // cumulative bubble and the updated text is spoken
    // at re-claim; final presentation stays silent.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u4", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u4", "session_id" to "chat-1"), seq = 14))
    t.feed(event("agent.status", mapOf(
        "activity_code" to "waiting_for_subagents",
        "session_id" to "chat-1"), seq = 15))
    t.feed(event("delta.message_done", mapOf(
        "message_id" to "r6", "parent_message_id" to "u4",
        "session_id" to "chat-1", "display_text" to "途中"), seq = 16))
    check("early: first snapshot claimed",
        t.claimEarlyReplyText() == "途中")
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r6", "parent_message_id" to "u4",
        "session_id" to "chat-1", "display_text" to "途中の更新"), seq = 17))
    val replacedEarly = t.claimEarlyReply()
    check("early: replaced text re-claimed",
        replacedEarly?.displayText == "途中の更新")
    check("early: replaced text spoken at re-claim",
        replacedEarly?.spokenText == "途中の更新")
    check("early: replaced text not re-spoken at final",
        t.finalSpokenText() == "")
    t.endTurn()

    // beginTurn resets early state: same ids in a new
    // turn claim and speak afresh.
    t.beginTurn()
    t.acknowledge(mapOf("result" to mapOf(
        "message_id" to "u5", "session_id" to "chat-1")))
    t.feed(event("message.user",
        mapOf("message_id" to "u5", "session_id" to "chat-1"), seq = 18))
    t.feed(event("agent.status", mapOf(
        "activity_code" to "thinking",
        "session_id" to "chat-1"), seq = 19))
    t.feed(event("message.assistant", mapOf(
        "message_id" to "r6", "parent_message_id" to "u5",
        "session_id" to "chat-1", "display_text" to "途中の更新"), seq = 20))
    check("early: reset per turn",
        t.claimEarlyReplyText() == "途中の更新")
    t.endTurn()
}

fun main() {
    wavTests()
    levelTests()
    pendingRequestTests()
    stripControlsTests()
    payloadTests()
    trackerTests()
    earlyReplyTests()
    speakAllTests()
    spokenTextTests()
    speechQueueTests()
    userUtteranceTests()
    historyFetchTests()
    sendQueueTests()
    println("checks=$checks failures=$failures")
    if (failures > 0) exitProcess(1)
}

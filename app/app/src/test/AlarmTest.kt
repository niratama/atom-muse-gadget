package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    val now = 1_800_000_000_000L

    // Label validation.
    check("label default", Alarm.normalizeLabel(null) == "アラーム")
    check("label blank default",
        Alarm.normalizeLabel("  ") == "アラーム")
    check("label trim", Alarm.normalizeLabel(" 起床 ") == "起床")
    check("label too long",
        Alarm.normalizeLabel("あ".repeat(101)) == null)
    check("label control",
        Alarm.normalizeLabel("a\nb") == null)

    // alarm.set params (numbers arrive as Double).
    val ok = Alarm.parseSetParams(
        mapOf(
            "at_epoch_ms" to (now + 600_000).toDouble(),
            "label" to "10分タイマー"
        ), now
    )
    check("set ok", ok is Alarm.SetRequest.Ok &&
        ok.atMs == now + 600_000 && ok.label == "10分タイマー")
    val okNoLabel = Alarm.parseSetParams(
        mapOf("at_epoch_ms" to (now + 60_000).toDouble()), now
    )
    check("set default label", okNoLabel is Alarm.SetRequest.Ok &&
        okNoLabel.label == "アラーム")
    check("set long accepted", Alarm.parseSetParams(
        mapOf("at_epoch_ms" to now + 60_000), now
    ) is Alarm.SetRequest.Ok)
    check("set missing at", Alarm.parseSetParams(
        emptyMap(), now
    ) is Alarm.SetRequest.Err)
    check("set past", Alarm.parseSetParams(
        mapOf("at_epoch_ms" to (now - 1).toDouble()), now
    ) is Alarm.SetRequest.Err)
    check("set now is past", Alarm.parseSetParams(
        mapOf("at_epoch_ms" to now.toDouble()), now
    ) is Alarm.SetRequest.Err)
    check("set too far", Alarm.parseSetParams(
        mapOf(
            "at_epoch_ms" to
                (now + Alarm.MAX_HORIZON_MS + 1).toDouble()
        ), now
    ) is Alarm.SetRequest.Err)
    check("set fractional", Alarm.parseSetParams(
        mapOf("at_epoch_ms" to now + 60_000.5), now
    ) is Alarm.SetRequest.Err)
    check("set string at", Alarm.parseSetParams(
        mapOf("at_epoch_ms" to "tomorrow"), now
    ) is Alarm.SetRequest.Err)
    check("set label type", Alarm.parseSetParams(
        mapOf(
            "at_epoch_ms" to (now + 60_000).toDouble(),
            "label" to 42.0
        ), now
    ) is Alarm.SetRequest.Err)

    // alarm.cancel params.
    check("cancel ok",
        Alarm.parseCancelParams(mapOf("id" to "a123")) == "a123")
    check("cancel missing",
        Alarm.parseCancelParams(emptyMap()) == null)
    check("cancel blank",
        Alarm.parseCancelParams(mapOf("id" to " ")) == null)

    // Registry round-trip, incl. escaped label.
    val a = Alarm.Entry("a1", now + 3_600_000, "起床")
    val b = Alarm.Entry("a2", now + 600_000, "薬\\メモ")
    val round = Alarm.parse(Alarm.serialize(listOf(a, b)))
    check("round-trip sorted", round == listOf(b, a))
    check("parse empty", Alarm.parse(null).isEmpty() &&
        Alarm.parse("").isEmpty())
    check("parse skips malformed",
        Alarm.parse("garbage\n${Alarm.serialize(listOf(a))}")
            == listOf(a))
    check("parse dedupes id",
        Alarm.parse(
            Alarm.serialize(listOf(a)) + "\n" +
                Alarm.serialize(listOf(a))
        ) == listOf(a))

    // Upsert / remove / cap.
    check("upsert replace",
        Alarm.upsert(listOf(a), a.copy(label = "変更"))
            .single().label == "変更")
    check("remove", Alarm.remove(listOf(a, b), "a1") == listOf(b))
    val full = (1..Alarm.MAX_ENTRIES).map {
        Alarm.Entry("id$it", now + it * 60_000L)
    }
    check("upsert cap",
        Alarm.upsert(full, Alarm.Entry("new", now + 1)).size ==
            Alarm.MAX_ENTRIES)

    // Stale prune: just-missed kept, long-stale dropped.
    check("prune keeps just missed",
        Alarm.pruneStale(
            listOf(Alarm.Entry("x", now - 60_000)), now
        ).size == 1)
    check("prune drops stale",
        Alarm.pruneStale(
            listOf(
                Alarm.Entry(
                    "x", now - Alarm.STALE_GRACE_MS - 1
                )
            ), now
        ).isEmpty())

    // Snooze + spoken text.
    check("snooze 5min",
        Alarm.snoozed(a, now).atMs == now + 300_000 &&
            Alarm.snoozed(a, now).id == a.id)
    check("spoken label",
        Alarm.spokenText(a) == "アラームです。起床")
    check("spoken default",
        Alarm.spokenText(Alarm.Entry("x", now)) == "アラームです。")

    // Payloads / specs.
    val setPayload = Alarm.setPayload(a)
    check("set payload", setPayload["ok"] == true &&
        (setPayload["alarm"] as Map<*, *>)["id"] == "a1")
    val listPayload = Alarm.listPayload(listOf(a, b), now)
    check("list payload sorted",
        (listPayload["alarms"] as List<*>).size == 2 &&
            ((listPayload["alarms"] as List<*>)[0]
                as Map<*, *>)["id"] == "a2" &&
            listPayload["now_epoch_ms"] == now)
    check("error payload",
        Alarm.errorPayload("x", now)["ok"] == false)
    check("cancel payload",
        Alarm.cancelPayload("a1", true)["removed"] == true)
    check("specs declare params",
        (Alarm.setSpec()["required"] as Map<*, *>)
            .containsKey("at_epoch_ms") &&
            (Alarm.cancelSpec()["required"] as Map<*, *>)
                .containsKey("id") &&
            (Alarm.listSpec()["required"] as Map<*, *>).isEmpty())

    // Summary / subtitle / masked log.
    check("summary empty",
        Alarm.summary(emptyList()) { "t" }.startsWith("未登録"))
    check("summary next",
        Alarm.summary(listOf(a, b)) { "12:00" }
            .startsWith("2件・次は12:00"))
    check("subtitle",
        Alarm.listSubtitle(a) { "12/17 07:00" } ==
            "12/17 07:00・タップで取消")
    check("log masks label",
        !Alarm.logLine("set", a).contains("起床") &&
            Alarm.logLine("set", a).contains("labelLen=2"))

    // Ring queue (record 83 #14-2): same-minute alarms
    // wait instead of replacing (and losing) the first.
    val rq = Alarm.RingQueue()
    val r1 = Alarm.Entry("r1", now, "一")
    val r2 = Alarm.Entry("r2", now, "二")
    val r3 = Alarm.Entry("r3", now, "三")
    check("ringq first rings now", rq.offer(r1) &&
        rq.current == r1 && rq.waitingCount == 0)
    check("ringq second waits", !rq.offer(r2) &&
        rq.current == r1 && rq.waitingCount == 1)
    check("ringq third waits fifo", !rq.offer(r3) &&
        rq.waitingIds() == listOf("r2", "r3"))
    check("ringq duplicate current refused", !rq.offer(r1) &&
        rq.waitingCount == 2)
    check("ringq duplicate waiting refused", !rq.offer(r2) &&
        rq.waitingCount == 2)
    check("ringq finish promotes second",
        rq.finish() == r2 && rq.current == r2 &&
            rq.waitingCount == 1)
    check("ringq cancel waiting",
        rq.cancel("r3") ==
            Alarm.RingQueue.CancelResult.Waiting &&
            rq.current == r2 && rq.waitingCount == 0)
    check("ringq cancel unknown",
        rq.cancel("nope") ==
            Alarm.RingQueue.CancelResult.Unknown)
    check("ringq cancel current",
        rq.cancel("r2") ==
            Alarm.RingQueue.CancelResult.Current(r2) &&
            rq.current == null)
    check("ringq finish empty", rq.finish() == null)
    rq.offer(r1); rq.offer(r2)
    check("ringq clear counts all", rq.clear() == 2 &&
        rq.current == null && rq.waitingCount == 0)

    // Snooze at the cap (#14-2): upsertForce saves past
    // MAX_ENTRIES and parse keeps the overflow, while
    // plain upsert still refuses a new id when full.
    val snoozedFull = Alarm.upsertForce(
        full, Alarm.Entry("snoozed", now + 300_000)
    )
    check("upsertForce past cap",
        snoozedFull.size == Alarm.MAX_ENTRIES + 1 &&
            snoozedFull.any { it.id == "snoozed" })
    check("parse keeps over-cap registry",
        Alarm.parse(Alarm.serialize(snoozedFull)).size ==
            Alarm.MAX_ENTRIES + 1)
    check("upsertForce replaces in place",
        Alarm.upsertForce(full, full[0].copy(label = "変更"))
            .size == Alarm.MAX_ENTRIES)

    println("alarm checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

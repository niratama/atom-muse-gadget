package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // Validation.
    check("name ok", Geofence.normalizeName(" 川口駅 ") == "川口駅")
    check("name empty", Geofence.normalizeName(" ") == null)
    check("name too long",
        Geofence.normalizeName("あ".repeat(33)) == null)
    check("message ok",
        Geofence.normalizeMessage("回収") == "回収")
    check("message empty", Geofence.normalizeMessage("") == null)
    check("lat range", Geofence.validLatitude(35.0) &&
        !Geofence.validLatitude(91.0) &&
        !Geofence.validLatitude(Double.NaN))
    check("lon range", Geofence.validLongitude(139.0) &&
        !Geofence.validLongitude(181.0))
    check("radius choices", Geofence.validRadius(300) &&
        !Geofence.validRadius(250))

    val entry = Geofence.validated(
        id = "abc", name = "川口駅",
        latitude = 35.0, longitude = 139.0,
        radiusM = 300, message = "アニメイトでリストバンド回収",
        once = true, enabled = true
    )!!
    check("validated defaults",
        !entry.inside && entry.candidateCount == 0)
    check("validated rejects bad lat",
        Geofence.validated(
            "x", "n", 999.0, 139.0, 300, "m",
            once = true, enabled = true
        ) == null)

    // Registry round-trip, incl. escaping and state.
    val tricky = entry.copy(
        id = "def", name = "駅\\前口",
        message = "行\\1", once = false,
        inside = true, candidateCount = 1
    )
    val round = Geofence.parse(
        Geofence.serialize(listOf(entry, tricky))
    )
    check("round-trip size", round.size == 2)
    check("round-trip entry", round[0] == entry)
    check("round-trip escaping", round[1] == tricky)
    check("parse empty", Geofence.parse(null).isEmpty() &&
        Geofence.parse("").isEmpty())
    check("parse skips malformed",
        Geofence.parse("junk\n" +
            Geofence.serialize(listOf(entry))).size == 1)
    check("parse skips bad coords",
        Geofence.parse(
            "id\t1\t1\t0\t0\t300\t999\t139\t名前\t文"
        ).isEmpty())
    check("upsert replaces",
        Geofence.upsert(listOf(entry),
            entry.copy(name = "新")).single().name == "新")
    check("remove",
        Geofence.remove(listOf(entry, tricky), "abc")
            .single().id == "def")
    val full = (1..Geofence.MAX_ENTRIES).map {
        entry.copy(id = "id$it")
    }
    check("upsert cap",
        Geofence.upsert(full, entry.copy(id = "new"))
            .size == Geofence.MAX_ENTRIES)

    // Distance: 0.001 deg latitude is about 111 m.
    val d = Geofence.distanceM(35.0, 139.0, 35.001, 139.0)
    check("distance ~111m", d in 105.0..118.0)
    check("distance zero",
        Geofence.distanceM(35.0, 139.0, 35.0, 139.0) == 0.0)

    // Policy: two consecutive candidates fire (once disables).
    val c1 = Geofence.evaluate(entry, 250.0, 20.0)
    check("candidate 1",
        c1.decision == Geofence.Decision.CANDIDATE &&
            c1.entry.candidateCount == 1 && c1.entry.enabled)
    val c2 = Geofence.evaluate(c1.entry, 240.0, 20.0)
    check("fire on 2nd",
        c2.decision == Geofence.Decision.FIRE &&
            c2.entry.inside && !c2.entry.enabled &&
            c2.entry.candidateCount == 0)
    // Disabled entry never evaluates (once already fired).
    check("disabled none",
        Geofence.evaluate(c2.entry, 0.0, 0.0).decision ==
            Geofence.Decision.NONE)
    // Refused send re-arms.
    val rearmed = Geofence.rearmAfterRefused(c2.entry)
    check("rearm", rearmed.enabled && !rearmed.inside &&
        rearmed.candidateCount == 0)

    // Dropped queued fire re-arms only the fired once
    // entry (record 83 #17); edited/repeat/unknown ids
    // are left alone.
    val firedOnce = c2.entry
    val repeatFired = entry.copy(
        id = "rep", once = false, inside = true)
    val edited = firedOnce.copy(id = "ed", enabled = true)
    val (rearmedAll, rearmedCount) = Geofence.rearmDropped(
        listOf(firedOnce, repeatFired, edited),
        listOf(firedOnce.id, "rep", "ed", "ghost")
    )
    check("rearmDropped count", rearmedCount == 1)
    check("rearmDropped once re-armed",
        rearmedAll[0].enabled && !rearmedAll[0].inside &&
            rearmedAll[0].candidateCount == 0)
    check("rearmDropped repeat untouched",
        rearmedAll[1] == repeatFired)
    check("rearmDropped edited untouched",
        rearmedAll[2] == edited)
    check("rearmDropped empty ids no-op",
        Geofence.rearmDropped(listOf(firedOnce), emptyList()) ==
            (listOf(firedOnce) to 0))

    // Accuracy credit: 380 m away with 100 m accuracy is a
    // candidate for a 300 m area; with 10 m it is not.
    check("accuracy credited",
        Geofence.evaluate(entry, 380.0, 100.0).decision ==
            Geofence.Decision.CANDIDATE)
    check("accuracy small no candidate",
        Geofence.evaluate(entry, 380.0, 10.0).decision ==
            Geofence.Decision.NONE)
    // Credit is capped: a +/-5 km fix 2 km away must not fire.
    check("accuracy capped",
        Geofence.evaluate(entry, 2000.0, 5000.0).decision ==
            Geofence.Decision.NONE)
    // No accuracy reported: plain distance.
    check("no accuracy",
        Geofence.evaluate(entry, 299.0, null).decision ==
            Geofence.Decision.CANDIDATE)

    // Non-candidate breaks the consecutive run.
    val broken = Geofence.evaluate(c1.entry, 900.0, 10.0)
    check("run broken",
        broken.decision == Geofence.Decision.NONE &&
            broken.entry.candidateCount == 0)

    // Repeat entry: fires, stays enabled, no re-fire inside,
    // exit beyond radius+100 re-arms.
    val repeat = entry.copy(once = false)
    val r1 = Geofence.evaluate(repeat, 100.0, 10.0).entry
    val r2 = Geofence.evaluate(r1, 100.0, 10.0)
    check("repeat fire stays enabled",
        r2.decision == Geofence.Decision.FIRE &&
            r2.entry.enabled && r2.entry.inside)
    check("inside no refire",
        Geofence.evaluate(r2.entry, 50.0, 10.0).decision ==
            Geofence.Decision.NONE)
    check("hysteresis holds inside",
        Geofence.evaluate(r2.entry, 390.0, 10.0).let {
            it.decision == Geofence.Decision.NONE &&
                it.entry.inside
        })
    val exited = Geofence.evaluate(r2.entry, 450.0, 10.0)
    check("exit re-arms",
        exited.decision == Geofence.Decision.EXIT &&
            !exited.entry.inside)

    // Record 83 #8: exit accuracy is uncapped. A coarse
    // network fix (450 m, +/-500 m) while truly inside a
    // 200 m area must not exit (the capped formula gave
    // 450-100=350 > 200+100, one-shot EXIT + re-fire).
    val inside200 = entry.copy(
        radiusM = 200, once = false, inside = true
    )
    check("coarse fix no false exit",
        Geofence.evaluate(inside200, 450.0, 500.0).let {
            it.decision == Geofence.Decision.NONE && it.entry.inside
        })
    // But a coarse fix whose whole error circle is beyond
    // radius+margin still exits, so coarse-only fixes
    // after leaving cannot stick inside.
    check("coarse fix certain exit",
        Geofence.evaluate(inside200, 1000.0, 500.0).let {
            it.decision == Geofence.Decision.EXIT &&
                !it.entry.inside
        })
    // Exit boundary on plain distance: radius+100 holds,
    // beyond exits.
    check("exit boundary holds",
        Geofence.evaluate(r2.entry, 400.0, 0.0).decision ==
            Geofence.Decision.NONE)
    check("exit boundary exits",
        Geofence.evaluate(r2.entry, 401.0, 0.0).decision ==
            Geofence.Decision.EXIT)
    // Invalid accuracy never exits.
    check("nan accuracy no exit",
        Geofence.evaluate(r2.entry, 5000.0, Double.NaN).let {
            it.decision == Geofence.Decision.NONE && it.entry.inside
        })

    // Coarse fixes are ignored for entry judgement: no
    // candidate even at distance 0, and no candidate-run
    // reset (record 83 #8).
    check("coarse fix no candidate",
        Geofence.evaluate(entry, 0.0, 500.0).let {
            it.decision == Geofence.Decision.NONE &&
                it.entry.candidateCount == 0
        })
    check("coarse fix keeps candidate run",
        Geofence.evaluate(c1.entry, 450.0, 500.0).let {
            it.decision == Geofence.Decision.NONE &&
                it.entry.candidateCount == 1
        })
    check("coarse threshold",
        !Geofence.isCoarseFix(null) &&
            !Geofence.isCoarseFix(300.0) &&
            Geofence.isCoarseFix(301.0) &&
            Geofence.isCoarseFix(Double.NaN) &&
            Geofence.isCoarseFix(-1.0))
    check("accuracy 300 still candidate",
        Geofence.evaluate(entry, 350.0, 300.0).decision ==
            Geofence.Decision.CANDIDATE)
    // Candidate reset needs certainty too: 450 m +/-250 m
    // could still be inside a 300 m area (run kept), while
    // 600 m +/-250 m is certainly outside (run broken).
    check("ambiguous fix keeps candidate run",
        Geofence.evaluate(c1.entry, 450.0, 250.0).let {
            it.decision == Geofence.Decision.NONE &&
                it.entry.candidateCount == 1
        })
    check("certain outside breaks candidate run",
        Geofence.evaluate(c1.entry, 600.0, 250.0).let {
            it.decision == Geofence.Decision.NONE &&
                it.entry.candidateCount == 0
        })
    // Stale-cache threshold for the monitor filter.
    check("stale threshold",
        !Geofence.isStaleFix(0L) &&
            !Geofence.isStaleFix(Geofence.MAX_FIX_AGE_MS) &&
            Geofence.isStaleFix(Geofence.MAX_FIX_AGE_MS + 1))

    // Cadence by nearest distance.
    check("cadence far",
        Geofence.cadence(2000.0) == (60_000L to 100f))
    check("cadence unknown far",
        Geofence.cadence(null) == (60_000L to 100f))
    check("cadence near",
        Geofence.cadence(800.0) == (15_000L to 25f))
    // Hysteresis (record 83 low): near holds to 1.2 km,
    // far enters only at 1 km; boundary alternation
    // cannot flip the band each fix.
    check("cadence hysteresis holds near",
        Geofence.cadence(1100.0, wasNear = true) ==
            (15_000L to 25f))
    check("cadence hysteresis far stays far",
        Geofence.cadence(1100.0, wasNear = false) ==
            (60_000L to 100f))
    check("cadence hysteresis exits past 1.2km",
        Geofence.cadence(1201.0, wasNear = true) ==
            (60_000L to 100f))
    check("cadence hysteresis enters at 1km",
        Geofence.cadence(1000.0, wasNear = false) ==
            (15_000L to 25f))
    check("cadence hysteresis unknown is far",
        !Geofence.cadenceNear(null, wasNear = true))

    // Canned text: name/time/message, no coordinates.
    val text = Geofence.cannedText(entry, "11:30")
    check("canned wording",
        text == "エリアリマインダー『川口駅』に入りました" +
            "（11:30）。リマインド: アニメイトでリストバンド回収")
    check("canned hides coords",
        "35.0" !in text && "139" !in text)

    // Logs: band/accuracy only, no name/coords/exact distance.
    val fixLog = Geofence.fixLogLine(
        "gps", 250.0, 18.0, 1, Geofence.Decision.CANDIDATE
    )
    check("fix log band", "band=100-300m" in fixLog)
    check("fix log hides name/coords",
        "川口駅" !in fixLog && "35" !in fixLog)
    val fireLog = Geofence.fireLogLine(entry, "sent")
    check("fire log masked",
        "nameLen=3" in fireLog && "川口駅" !in fireLog)
    check("bands",
        Geofence.distanceBand(50.0) == "<100m" &&
            Geofence.distanceBand(450.0) == "300-500m" &&
            Geofence.distanceBand(700.0) == "500m-1km" &&
            Geofence.distanceBand(2000.0) == "1-3km" &&
            Geofence.distanceBand(9000.0) == ">3km")

    // Summary / subtitle: no coordinates.
    check("summary empty",
        Geofence.summary(emptyList()).startsWith("未登録"))
    check("summary counts",
        Geofence.summary(listOf(entry, tricky))
            .startsWith("2件登録・有効2件"))
    check("subtitle",
        Geofence.listSubtitle(entry) ==
            "有効・入る・半径300m・一回だけ・タップで編集・削除")

    // Invoke params (0.18.17): numbers arrive as Double.
    val setOk = Geofence.parseSetParams(mapOf(
        "name" to "川口駅", "latitude" to 35.8,
        "longitude" to 139.7, "message" to "回収"
    ))
    check("set params defaults", setOk is Geofence.SetRequest.Ok &&
        setOk.id == null && setOk.radiusM == 300 &&
        setOk.once && setOk.enabled)
    val setFull = Geofence.parseSetParams(mapOf(
        "id" to "g123", "name" to "駅", "latitude" to 35,
        "longitude" to 139, "message" to "用事",
        "radius_m" to 500.0, "once" to false,
        "enabled" to false
    ))
    check("set params full", setFull is Geofence.SetRequest.Ok &&
        setFull.id == "g123" && setFull.radiusM == 500 &&
        !setFull.once && !setFull.enabled &&
        setFull.latitude == 35.0)
    fun setErr(params: Map<String, Any?>) =
        Geofence.parseSetParams(params) is Geofence.SetRequest.Err
    val base = mapOf<String, Any?>(
        "name" to "駅", "latitude" to 35.8,
        "longitude" to 139.7, "message" to "用事"
    )
    check("set missing name", setErr(base - "name"))
    check("set missing lat", setErr(base - "latitude"))
    check("set lat range", setErr(base + ("latitude" to 91.0)))
    check("set lon type", setErr(base + ("longitude" to "139")))
    check("set radius choice", setErr(base + ("radius_m" to 250.0)))
    check("set radius fractional",
        setErr(base + ("radius_m" to 300.5)))
    check("set once type", setErr(base + ("once" to "yes")))
    check("set name too long",
        setErr(base + ("name" to "あ".repeat(33))))
    check("set message empty", setErr(base + ("message" to " ")))
    check("set id invalid", setErr(base + ("id" to "a\tb")))
    check("cancel params",
        Geofence.parseCancelParams(mapOf("id" to " g1 ")) == "g1" &&
            Geofence.parseCancelParams(emptyMap()) == null &&
            Geofence.parseCancelParams(mapOf("id" to 3)) == null)

    // Specs / payloads: coordinates in responses only.
    check("command names",
        Geofence.SET_COMMAND == "geofence.set" &&
            Geofence.CANCEL_COMMAND == "geofence.cancel" &&
            Geofence.LIST_COMMAND == "geofence.list")
    val setSpec = Geofence.setSpec()
    check("set spec required",
        (setSpec["required"] as Map<*, *>).keys ==
            setOf("name", "latitude", "longitude", "message"))
    val payload = Geofence.setPayload(entry)
    @Suppress("UNCHECKED_CAST")
    val geo = payload["geofence"] as Map<String, Any?>
    check("set payload fields", payload["ok"] == true &&
        geo["id"] == "abc" && geo["radius_m"] == 300 &&
        geo["once"] == true && geo["enabled"] == true)
    check("payload includes coords (record 143)",
        geo["latitude"] == 35.0 && geo["longitude"] == 139.0 &&
            geo["transition"] == "enter")
    val list = Geofence.listPayload(listOf(entry))
    check("list payload", list["ok"] == true &&
        (list["geofences"] as List<*>).size == 1)
    check("cancel payload",
        Geofence.cancelPayload("abc", true) ==
            mapOf("ok" to true, "id" to "abc", "removed" to true))
    check("error payload",
        Geofence.errorPayload("x") ==
            mapOf("ok" to false, "error" to "x"))
    val setLog = Geofence.logLine("set", entry)
    check("set log masked", "nameLen=3" in setLog &&
        "川口駅" !in setLog && "35" !in setLog &&
        "回収" !in setLog)

    // Transition (record 143): exit-only confirms inside
    // silently, fires on exit; both fires each crossing.
    val exitOnly = entry.copy(
        once = false, transition = Geofence.Transition.EXIT)
    val x1 = Geofence.evaluate(exitOnly, 100.0, 10.0)
    val x2 = Geofence.evaluate(x1.entry, 100.0, 10.0)
    check("exit-only silent enter",
        x2.decision == Geofence.Decision.NONE && x2.entry.inside)
    val x3 = Geofence.evaluate(x2.entry, 900.0, 10.0)
    check("exit-only fires on exit",
        x3.decision == Geofence.Decision.FIRE &&
            x3.fired == Geofence.Transition.EXIT &&
            !x3.entry.inside)
    val both = entry.copy(
        once = true, transition = Geofence.Transition.BOTH)
    val b1 = Geofence.evaluate(both, 100.0, 10.0)
    val b2 = Geofence.evaluate(b1.entry, 100.0, 10.0)
    check("both fires on enter, once disables",
        b2.decision == Geofence.Decision.FIRE &&
            b2.fired == Geofence.Transition.ENTER &&
            !b2.entry.enabled)
    val exitOnce = entry.copy(
        once = true, inside = true,
        transition = Geofence.Transition.EXIT)
    val e1 = Geofence.evaluate(exitOnce, 900.0, 10.0)
    check("exit once disables",
        e1.decision == Geofence.Decision.FIRE &&
            !e1.entry.enabled)
    val exitRearm = Geofence.rearmAfterRefused(
        e1.entry, Geofence.Transition.EXIT)
    check("exit rearm back inside",
        exitRearm.enabled && exitRearm.inside)
    check("exit canned text",
        "から出ました" in Geofence.cannedText(
            entry, "11:30", Geofence.Transition.EXIT))
    // Registry: transition round-trips; legacy 10-field
    // lines parse as ENTER.
    val parsedExit = Geofence.parse(
        Geofence.serialize(listOf(exitOnly)))
    check("transition round-trip",
        parsedExit.single().transition ==
            Geofence.Transition.EXIT)
    val legacy = Geofence.serialize(listOf(entry))
        .substringBeforeLast("\t")
    check("legacy registry parses as enter",
        Geofence.parse(legacy).single().transition ==
            Geofence.Transition.ENTER)
    val setExit = Geofence.parseSetParams(
        base + ("transition" to "exit"))
    check("set transition exit",
        setExit is Geofence.SetRequest.Ok &&
            setExit.transition == Geofence.Transition.EXIT)
    check("set transition invalid", setErr(
        base + ("transition" to "dwell")))

    // Destination chat (record 148): null unspecified,
    // "" main, UUID pinned.
    val uuid = "e8972ced-0bab-4922-b400-a75cd62465ae"
    check("target valid forms",
        Geofence.validTargetChatId(null) &&
            Geofence.validTargetChatId("") &&
            Geofence.validTargetChatId(uuid) &&
            !Geofence.validTargetChatId(uuid.uppercase()) &&
            !Geofence.validTargetChatId("main") &&
            !Geofence.validTargetChatId("chat-a"))
    check("target param absent unspecified",
        Geofence.normalizeTargetChatParam(null) ==
            (true to null))
    check("target param main",
        Geofence.normalizeTargetChatParam("main") ==
            (true to "") &&
            Geofence.normalizeTargetChatParam("") ==
                (true to "") &&
            Geofence.normalizeTargetChatParam(" main ") ==
                (true to ""))
    check("target param uuid lowercased",
        Geofence.normalizeTargetChatParam(uuid.uppercase()) ==
            (true to uuid))
    check("target param rejects junk",
        !Geofence.normalizeTargetChatParam("chat-a").first &&
            !Geofence.normalizeTargetChatParam(3).first &&
            !Geofence.normalizeTargetChatParam(
                "see $uuid please").first)
    check("target wire forms",
        Geofence.targetChatWire(null) == null &&
            Geofence.targetChatWire("") == "main" &&
            Geofence.targetChatWire(uuid) == uuid)
    val pinned = entry.copy(targetChatId = uuid)
    val pinnedMain = entry.copy(targetChatId = "")
    val pinnedB = pinnedMain.copy(id = "def")
    val plainC = entry.copy(id = "ghi")
    check("target registry round-trip",
        Geofence.parse(Geofence.serialize(
            listOf(pinned, pinnedB, plainC))) ==
            listOf(pinned, pinnedB, plainC))
    // Legacy lines: 11 fields (transition, no target)
    // and 10 fields (neither) parse as unspecified.
    val eleven = Geofence.serialize(listOf(pinned))
        .substringBeforeLast("\t")
    check("legacy 11-field target unspecified",
        Geofence.parse(eleven).single().targetChatId == null)
    val ten = eleven.substringBeforeLast("\t")
    check("legacy 10-field target unspecified",
        Geofence.parse(ten).single().let {
            it.targetChatId == null &&
                it.transition == Geofence.Transition.ENTER
        })
    check("registry skips bad target field",
        Geofence.parse(
            Geofence.serialize(listOf(entry)) + "\tjunk"
        ).isEmpty())
    check("resolve pinned beats current",
        Geofence.resolveTargetChatId(pinned, "other") == uuid &&
            Geofence.resolveTargetChatId(pinnedMain, uuid) == "" &&
            Geofence.resolveTargetChatId(entry, uuid) == uuid &&
            Geofence.resolveTargetChatId(entry, "") == "")
    check("has pinned target",
        Geofence.hasPinnedTarget(pinned) &&
            Geofence.hasPinnedTarget(pinnedMain) &&
            !Geofence.hasPinnedTarget(entry))
    val setPinned = Geofence.parseSetParams(
        base + ("chat_session_id" to uuid))
    check("set chat_session_id uuid",
        setPinned is Geofence.SetRequest.Ok &&
            setPinned.targetChatId == uuid)
    val setMain = Geofence.parseSetParams(
        base + ("chat_session_id" to "main"))
    check("set chat_session_id main",
        setMain is Geofence.SetRequest.Ok &&
            setMain.targetChatId == "")
    check("set chat_session_id absent unspecified",
        setOk is Geofence.SetRequest.Ok &&
            setOk.targetChatId == null)
    check("set chat_session_id invalid", setErr(
        base + ("chat_session_id" to "atom-chat")))
    check("set spec has chat_session_id",
        "chat_session_id" in
            (setSpec["optional"] as Map<*, *>).keys)
    @Suppress("UNCHECKED_CAST")
    val pinnedGeo = Geofence.setPayload(pinned)["geofence"]
        as Map<String, Any?>
    check("payload chat_session_id",
        pinnedGeo["chat_session_id"] == uuid &&
            geo["chat_session_id"] == null &&
            (Geofence.setPayload(pinnedMain)["geofence"]
                as Map<*, *>)["chat_session_id"] == "main")
    check("set log target masked",
        "target=pinned" in Geofence.logLine("set", pinned) &&
            uuid !in Geofence.logLine("set", pinned) &&
            "target=current" in Geofence.logLine("set", entry))
    val choices = Geofence.targetChoices(
        listOf("Atom" to uuid, "メイン" to "",
            "Atom" to uuid), null)
    check("target choices current/main/chats dedup",
        choices == listOf<Pair<String, String?>>(
            "現在のチャット" to null,
            "メイン" to "",
            "Atom" to uuid))
    val orphan = "11111111-2222-3333-4444-555555555555"
    check("target choices keeps unknown pin",
        Geofence.targetChoices(
            listOf("Atom" to uuid), orphan).last() ==
            ("11111111…" to orphan))
    check("target labels",
        Geofence.targetLabelJa(null) == "現在のチャット" &&
            Geofence.targetLabelJa("") == "メイン" &&
            Geofence.targetLabelJa(uuid) { "Atom" } == "Atom" &&
            Geofence.targetLabelJa(uuid) == "e8972ced…")
    check("subtitle names pinned target",
        Geofence.listSubtitle(pinned) { "Atom" } ==
            "有効・入る・半径300m・一回だけ・" +
                "送信先:Atom・タップで編集・削除" &&
            Geofence.listSubtitle(pinnedMain) ==
                "有効・入る・半径300m・一回だけ・" +
                    "送信先:メイン・タップで編集・削除")

    println("geofence checks=$checks failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

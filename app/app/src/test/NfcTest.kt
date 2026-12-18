package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    val uid = byteArrayOf(0x04, 0xA3.toByte(), 0x1F, 0x00, 0x7E, 0xFF.toByte(), 0x42)
    val other = byteArrayOf(0x04, 0x11, 0x22, 0x33)

    // UID hex for the screen.
    check("uid hex", NfcTag.uidHex(uid) == "04:A3:1F:00:7E:FF:42")
    check("uid hex empty", NfcTag.uidHex(ByteArray(0)) == "")

    // Tech names shortened.
    check("short tech",
        NfcTag.shortTech("android.nfc.tech.NfcA") == "NfcA")
    check("short tech unknown", NfcTag.shortTech("Foo") == "Foo")

    val info = NfcTag.Info(
        uid = uid,
        techs = listOf(
            "android.nfc.tech.NfcA",
            "android.nfc.tech.MifareUltralight",
            "android.nfc.tech.Ndef"
        ),
        ndefPresent = true,
        ndefWritable = false,
        ndefMaxSize = 144,
        records = listOf(
            NfcTag.RecordInfo(1, "T", 12, "hello")
        )
    )

    // Log line: length/tech/same-as-prev, never the UID or
    // the NDEF payload preview.
    val log = NfcTag.logLine(info, count = 2, sameAsPrev = true)
    check("log has uidLen", "uidLen=7" in log)
    check("log has techs", "NfcA,MifareUltralight,Ndef" in log)
    check("log has sameAsPrev", "sameAsPrev=true" in log)
    check("log has record shape", "1/T/12B" in log)
    check("log hides uid", "04:A3" !in log && "A31F" !in log)
    check("log hides preview", "hello" !in log)

    // Tag-controlled record type in the log (record 83
    // low): control chars neutralized, length capped.
    val evil = info.copy(records = listOf(
        NfcTag.RecordInfo(1, "T\nforged: x\u0000" + "A".repeat(64), 3, null)
    ))
    val evilLog = NfcTag.logLine(evil, 1, null)
    check("log type no newline forged",
        "\n" !in evilLog && "forged" in evilLog)
    check("log type capped",
        evilLog.length < log.length + 80)
    check("sanitize token",
        NfcTag.sanitizeLogToken("a\tb\u007Fc") == "a?b?c" &&
            NfcTag.sanitizeLogToken("x".repeat(40)).length == 32)

    // Screen text: full UID + preview for the owner.
    val screen = NfcTag.screenText(info, count = 2, sameAsPrev = true)
    check("screen has uid", "04:A3:1F:00:7E:FF:42" in screen)
    check("screen same uid note", "前回と同じUID" in screen)
    check("screen has preview", "hello" in screen)
    check("screen uid-local note", "端末内だけ" in screen)

    // No-NDEF tag.
    val bare = NfcTag.Info(uid, listOf("android.nfc.tech.NfcA"), false)
    check("bare log", "ndef=false" in NfcTag.logLine(bare, 1, null))
    check("bare screen",
        "NDEF: なし" in NfcTag.screenText(bare, 1, null))
    check("first read sameAsPrev n/a",
        "sameAsPrev=n/a" in NfcTag.logLine(bare, 1, null))

    // Read error surfaces in both, without tag contents.
    val err = bare.copy(readError = "IOException")
    check("error log", "error=IOException" in NfcTag.logLine(err, 1, null))
    check("error screen",
        "読み取りエラー: IOException" in NfcTag.screenText(err, 1, null))

    // Info equality compares UID contents.
    check("info equals", info == info.copy(uid = uid.copyOf()))
    check("info not equals", info != info.copy(uid = other))

    // Debounce: same UID inside the window is suppressed,
    // after the window it counts again (stability check),
    // a different UID always counts.
    // Accepted carries count/sameAsPrev atomically
    // (record 83 #19).
    val d = NfcTag.Debounce(windowMs = 2000L)
    val first = d.accept(uid, 10_000L)
    check("first accepted", first != null)
    check("first count", first?.count == 1)
    check("first sameAsPrev null", first?.sameAsPrev == null)
    check("held tag suppressed", d.accept(uid, 11_000L) == null)
    val second = d.accept(uid, 12_000L)
    check("same uid after window", second != null)
    check("same uid flagged", second?.sameAsPrev == true)
    check("suppressed did not count", second?.count == 2)
    val third = d.accept(other, 12_100L)
    check("different uid immediate", third != null)
    check("different uid flagged", third?.sameAsPrev == false)
    check("count total", third?.count == 3)


    // Registry (0.18.8): round-trip, escaping, malformed lines.
    val e1 = NfcTag.Entry(NfcTag.uidKey(uid), "薬箱", NfcTag.Action.SEND)
    val e2 = NfcTag.Entry(NfcTag.uidKey(other), "玄関\\裏", NfcTag.Action.LOCAL)
    val stored = NfcTag.serialize(listOf(e1, e2))
    check("registry roundtrip", NfcTag.parse(stored) == listOf(e1, e2))
    check("registry empty", NfcTag.parse(null).isEmpty() &&
        NfcTag.parse("").isEmpty())
    check("registry skips malformed",
        NfcTag.parse("garbage\nzz\tsend\t名前\n" + stored) == listOf(e1, e2))
    check("registry dedupes uid",
        NfcTag.parse(stored + "\n" + stored).size == 2)
    check("find by uid", NfcTag.find(listOf(e1, e2), uid) == e1)
    check("find miss", NfcTag.find(listOf(e1), other) == null)
    val renamed = e1.copy(name = "薬", action = NfcTag.Action.LOCAL)
    check("upsert replaces in place",
        NfcTag.upsert(listOf(e1, e2), renamed) == listOf(renamed, e2))
    check("remove", NfcTag.remove(listOf(e1, e2), e1.uidKey) == listOf(e2))
    check("name trim", NfcTag.normalizeName("  薬箱 ") == "薬箱")
    check("name empty refused", NfcTag.normalizeName("   ") == null)
    check("name too long refused",
        NfcTag.normalizeName("あ".repeat(33)) == null)
    check("action fallback local",
        NfcTag.Action.fromPref("bogus") == NfcTag.Action.LOCAL)
    check("canned text",
        NfcTag.cannedText("薬箱", "08:30") ==
            "NFCタグ『薬箱』がかざされました（08:30）")
    check("local speech", NfcTag.localSpeech("玄関") == "玄関ですね")
    val alog = NfcTag.actionLogLine(e1, "sent")
    check("action log masked",
        "action=send" in alog && "薬箱" !in alog && e1.uidKey !in alog)

    // Registered debounce window is longer (10 s).
    val d2 = NfcTag.Debounce()
    check("registered first",
        d2.accept(uid, 0L, NfcTag.REGISTERED_DEBOUNCE_MS) != null)
    check("registered suppressed at 5s",
        d2.accept(uid, 5_000L, NfcTag.REGISTERED_DEBOUNCE_MS) == null)
    check("registered refires at 10s",
        d2.accept(uid, 10_000L, NfcTag.REGISTERED_DEBOUNCE_MS) != null)

    // Tap gate (record 83 #19): evaluated before the
    // debounce is consumed; alarm > dialog > recording.
    check("gate proceed",
        NfcTag.tapGate(true, false, false, false) ==
            NfcTag.TapGate.PROCEED)
    check("gate dialog",
        NfcTag.tapGate(true, true, false, false) ==
            NfcTag.TapGate.DIALOG_SHOWING)
    check("gate alarm wins over dialog",
        NfcTag.tapGate(true, true, true, true) ==
            NfcTag.TapGate.ALARM_RINGING)
    check("gate recording",
        NfcTag.tapGate(true, false, false, true) ==
            NfcTag.TapGate.RECORDING_OR_CAMERA)
    check("gate not resumed",
        NfcTag.tapGate(false, false, false, false) ==
            NfcTag.TapGate.NOT_RESUMED)

    // Full-screen list subtitle (0.18.9): action + edit
    // affordance, never the UID.
    check("list subtitle send",
        NfcTag.listSubtitle(e1) ==
            "Museへ送信・タップで編集・削除")
    check("list subtitle local, no uid",
        NfcTag.listSubtitle(e2).startsWith("ローカルのみ") &&
        e2.uidKey !in NfcTag.listSubtitle(e2))

    println("nfc: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

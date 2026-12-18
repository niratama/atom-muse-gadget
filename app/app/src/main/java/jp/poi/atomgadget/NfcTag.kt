package jp.poi.atomgadget

/**
 * Pure-JVM NFC tag logic: formatting / debounce from the
 * read spike (0.18.7, record 66) plus the tag registry
 * (0.18.8, record 67). No Android types here so it can be
 * unit-tested on the JVM (app/test-nfc.sh); MainActivity
 * owns NfcAdapter reader mode, Tag extraction and prefs.
 *
 * Privacy split (plan): the full UID lives only on the
 * device (screen + local prefs registry), never in logs,
 * records or chat. Logs carry length / tech / action /
 * name length only. The canned text sent to Muse carries
 * the owner-chosen tag name and time, not the UID.
 */
object NfcTag {

    /** One NDEF record, reduced to what the spike shows. */
    data class RecordInfo(
        val tnf: Int,
        val type: String,
        val payloadLen: Int,
        /** Decoded text/URI preview, screen only; may be null. */
        val preview: String? = null
    )

    data class Info(
        val uid: ByteArray,
        val techs: List<String>,
        val ndefPresent: Boolean,
        val ndefWritable: Boolean? = null,
        val ndefMaxSize: Int? = null,
        val records: List<RecordInfo> = emptyList(),
        val readError: String? = null
    ) {
        // ByteArray in a data class: identity equals/hashCode
        // would be misleading, so compare UID contents.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Info) return false
            return uid.contentEquals(other.uid) &&
                techs == other.techs &&
                ndefPresent == other.ndefPresent &&
                ndefWritable == other.ndefWritable &&
                ndefMaxSize == other.ndefMaxSize &&
                records == other.records &&
                readError == other.readError
        }

        override fun hashCode(): Int {
            var h = uid.contentHashCode()
            h = 31 * h + techs.hashCode()
            h = 31 * h + ndefPresent.hashCode()
            h = 31 * h + records.hashCode()
            return h
        }
    }

    /** Uppercase hex, colon-separated: "04:A3:1F:..." */
    fun uidHex(uid: ByteArray): String =
        uid.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    /** "android.nfc.tech.NfcA" -> "NfcA"; unknown stays whole. */
    fun shortTech(tech: String): String =
        tech.substringAfterLast('.', tech)

    fun shortTechs(techs: List<String>): List<String> =
        techs.map { shortTech(it) }

    /** Control chars -> '?', capped at 32 chars. */
    fun sanitizeLogToken(s: String): String =
        s.take(32).map { c ->
            if (c < ' ' || c == '\u007F') '?' else c
        }.joinToString("")

    /**
     * Log line: no UID, no NDEF payload. sameAsPrev lets the
     * log prove UID stability without printing it.
     */
    fun logLine(info: Info, count: Int, sameAsPrev: Boolean?): String {
        val sb = StringBuilder("nfc: read")
        sb.append(" count=").append(count)
        sb.append(" uidLen=").append(info.uid.size)
        sb.append(" sameAsPrev=").append(sameAsPrev?.toString() ?: "n/a")
        sb.append(" techs=").append(shortTechs(info.techs).joinToString(","))
        sb.append(" ndef=").append(info.ndefPresent)
        if (info.ndefPresent) {
            sb.append(" writable=").append(info.ndefWritable)
            sb.append(" maxSize=").append(info.ndefMaxSize)
            sb.append(" records=").append(info.records.size)
            if (info.records.isNotEmpty()) {
                sb.append(" recordTypes=")
                    .append(info.records.joinToString(",") {
                        // Tag-controlled text (record 83
                        // low): strip control characters
                        // and cap the length so a crafted
                        // type cannot forge log lines or
                        // flood the ring.
                        "${it.tnf}/${sanitizeLogToken(it.type)}/" +
                            "${it.payloadLen}B"
                    })
            }
        }
        if (info.readError != null) {
            // Error class/message only; callers must not put
            // tag contents in here.
            sb.append(" error=").append(info.readError)
        }
        return sb.toString()
    }

    /** Screen text (dialog): full UID for the owner's eyes. */
    fun screenText(info: Info, count: Int, sameAsPrev: Boolean?): String {
        val sb = StringBuilder()
        sb.append("UID: ").append(uidHex(info.uid))
            .append(" (").append(info.uid.size).append(" bytes)\n")
        sb.append("読み取り: ").append(count).append("回目")
        when (sameAsPrev) {
            true -> sb.append("（前回と同じUID）")
            false -> sb.append("（前回と違うUID）")
            null -> {}
        }
        sb.append("\nTech: ")
            .append(shortTechs(info.techs).joinToString(", "))
        sb.append("\nNDEF: ")
        if (!info.ndefPresent) {
            sb.append("なし")
        } else {
            sb.append("あり")
            if (info.ndefMaxSize != null) {
                sb.append("（最大 ").append(info.ndefMaxSize).append(" B")
                if (info.ndefWritable != null) {
                    sb.append(if (info.ndefWritable) "、書込可" else "、書込不可")
                }
                sb.append("）")
            }
            sb.append("\nレコード: ").append(info.records.size).append("件")
            for ((i, r) in info.records.withIndex()) {
                sb.append("\n").append(i + 1).append(". TNF=").append(r.tnf)
                    .append(" type=").append(r.type)
                    .append(" payload=").append(r.payloadLen).append(" B")
                if (!r.preview.isNullOrEmpty()) {
                    sb.append("\n   ").append(r.preview.take(120))
                }
            }
        }
        if (info.readError != null) {
            sb.append("\n読み取りエラー: ").append(info.readError)
        }
        sb.append("\n\n※UIDは端末内だけに保存されます。")
        return sb.toString()
    }

    /**
     * Reader mode can re-fire while a tag is held against
     * the phone; suppress the same UID for a short window
     * so the dialog/beep do not stack. A different UID, or
     * the same UID after the window, counts as a new read
     * (that is the stability check).
     */
    class Debounce(private val windowMs: Long = UNREGISTERED_DEBOUNCE_MS) {
        private var lastUid: ByteArray? = null
        private var lastAtMs: Long = Long.MIN_VALUE
        private var count: Int = 0

        /**
         * One accepted read, returned atomically with the
         * accept decision (record 83 #19): count and
         * sameAsPrev used to be separate fields read
         * after accept() returned, so a second binder
         * thread's accept could interleave and the first
         * read would log/dialog with the second's count.
         */
        data class Accepted(
            val count: Int,
            /** null on the first accepted read. */
            val sameAsPrev: Boolean?
        )

        /**
         * The accepted read, or null when suppressed.
         * [window] overrides the default: registered tags
         * use the longer anti-repeat window, unregistered
         * tags the short one so registration can be
         * retried quickly. Callers must run their ignore
         * gates (dialog/alarm/recording) BEFORE calling
         * this, so an ignored tap does not consume the
         * window (#19).
         */
        @Synchronized
        fun accept(
            uid: ByteArray, nowMs: Long,
            window: Long = windowMs
        ): Accepted? {
            val prev = lastUid
            if (prev != null && prev.contentEquals(uid) &&
                nowMs - lastAtMs in 0 until window
            ) {
                return null
            }
            val sameAsPrev = prev?.contentEquals(uid)
            lastUid = uid.copyOf()
            lastAtMs = nowMs
            count++
            return Accepted(count, sameAsPrev)
        }
    }

    /** Why a tap is ignored, or [PROCEED]. */
    enum class TapGate {
        PROCEED,
        /** A dialog is up; never overwrite its input. */
        DIALOG_SHOWING,
        /** Alarm ringing; stop/snooze owns the screen. */
        ALARM_RINGING,
        /** Recording / camera: taps are discarded. */
        RECORDING_OR_CAMERA,
        NOT_RESUMED
    }

    /**
     * Ignore-gate decision for one tap (record 83
     * #19), evaluated before the debounce is consumed:
     * a tap ignored for recording/camera used to burn
     * the registered tag's 10 s window, a re-read while
     * the registration dialog was open replaced it and
     * ate the typed name, and a tap during alarm
     * ringing put a dialog/TTS over stop/snooze.
     */
    fun tapGate(
        resumed: Boolean,
        dialogShowing: Boolean,
        alarmRinging: Boolean,
        recordingOrCamera: Boolean
    ): TapGate = when {
        !resumed -> TapGate.NOT_RESUMED
        alarmRinging -> TapGate.ALARM_RINGING
        dialogShowing -> TapGate.DIALOG_SHOWING
        recordingOrCamera -> TapGate.RECORDING_OR_CAMERA
        else -> TapGate.PROCEED
    }

    // -------------------------------------------------- registry (0.18.8)
    //
    // UID -> owner-chosen name + action, persisted by
    // MainActivity in ui prefs as one escaped line per tag:
    //   <uid hex, no colons, lowercase> TAB <action> TAB <name>
    // Names escape backslash / tab / CR / LF. Malformed
    // lines are skipped on parse so a corrupt pref cannot
    // wedge NFC handling.

    const val UNREGISTERED_DEBOUNCE_MS = 2000L
    /** Same registered tag does not re-fire for 10 s. */
    const val REGISTERED_DEBOUNCE_MS = 10_000L
    const val MAX_NAME_CHARS = 32
    const val MAX_TAGS = 32

    enum class Action(val prefValue: String, val labelJa: String) {
        LOCAL("local", "ローカルのみ（読み上げ）"),
        SEND("send", "Museへ送信");

        companion object {
            fun fromPref(value: String?): Action =
                values().firstOrNull { it.prefValue == value } ?: LOCAL
        }
    }

    data class Entry(
        /** Lowercase hex without colons; device-local only. */
        val uidKey: String,
        val name: String,
        val action: Action
    )

    fun uidKey(uid: ByteArray): String =
        uid.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** Trimmed name, or null when empty / too long / control chars. */
    fun normalizeName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) return null
        if (name.any { it.isISOControl() }) return null
        return name
    }

    fun find(entries: List<Entry>, uid: ByteArray): Entry? {
        val key = uidKey(uid)
        return entries.firstOrNull { it.uidKey == key }
    }

    /** Insert or replace in place; caps at [MAX_TAGS] (new tags beyond cap refused). */
    fun upsert(entries: List<Entry>, entry: Entry): List<Entry> {
        val idx = entries.indexOfFirst { it.uidKey == entry.uidKey }
        if (idx >= 0) {
            return entries.toMutableList().also { it[idx] = entry }
        }
        if (entries.size >= MAX_TAGS) return entries
        return entries + entry
    }

    fun remove(entries: List<Entry>, uidKey: String): List<Entry> =
        entries.filterNot { it.uidKey == uidKey }

    fun serialize(entries: List<Entry>): String =
        entries.joinToString("\n") { e ->
            listOf(e.uidKey, e.action.prefValue, escape(e.name))
                .joinToString("\t")
        }

    fun parse(text: String?): List<Entry> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (line in text.split("\n")) {
            val parts = line.split("\t")
            if (parts.size != 3) continue
            val key = parts[0].trim().lowercase()
            if (key.isEmpty() || key.length % 2 != 0 ||
                !key.all { it in '0'..'9' || it in 'a'..'f' }
            ) continue
            val name = normalizeName(unescape(parts[2])) ?: continue
            if (out.any { it.uidKey == key }) continue
            out.add(Entry(key, name, Action.fromPref(parts[1].trim())))
            if (out.size >= MAX_TAGS) break
        }
        return out
    }

    private fun escape(name: String): String = buildString {
        for (c in name) when (c) {
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(c)
        }
    }

    private fun unescape(text: String): String = buildString {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (text[i + 1]) {
                    't' -> append('\t')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    '\\' -> append('\\')
                    else -> { append(c); append(text[i + 1]) }
                }
                i += 2
            } else {
                append(c); i++
            }
        }
    }

    /**
     * Full-screen list row subtitle (0.18.9): action plus
     * the tap affordance. Deliberately no UID — the list is
     * for picking a tag by name; the UID stays in the edit
     * dialog only.
     */
    fun listSubtitle(entry: Entry): String =
        "${entry.action.labelJa}・タップで編集・削除"

    /** Canned text sent to Muse for a SEND tag (plan wording). */
    fun cannedText(name: String, timeHhMm: String): String =
        "NFCタグ『$name』がかざされました（$timeHhMm）"

    /** Local-only announcement for a LOCAL tag. */
    fun localSpeech(name: String): String = "${name}ですね"

    /** Masked action log: no UID, no tag name. */
    fun actionLogLine(entry: Entry, result: String): String =
        "nfc: action=${entry.action.prefValue} " +
            "nameLen=${entry.name.length} result=$result"
}

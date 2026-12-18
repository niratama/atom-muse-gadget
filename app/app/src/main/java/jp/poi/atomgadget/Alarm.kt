package jp.poi.atomgadget

/**
 * Pure-JVM alarm / timer logic (0.18.13, record 72):
 * registry (de)serialization, invoke-params parsing and
 * validation, command specs and result payloads, snooze
 * and stale-prune policy. No Android types here so it can
 * be unit-tested on the JVM (app/test-alarm.sh);
 * AlarmScheduler owns AlarmManager, AlarmReceiver +
 * GadgetRuntime own ringing, MainActivity owns the
 * settings list.
 *
 * Commands (plan §2): alarm.set (at_epoch_ms, label),
 * alarm.cancel (id), alarm.list. A timer is the same
 * path with at_epoch_ms = now + duration, converted by
 * the caller (Muse); the device rings on its own via
 * AlarmManager.setAlarmClock, so it fires offline.
 *
 * Labels are owner/Muse-chosen text shown on screen and
 * read aloud; logs carry label length only.
 */
object Alarm {

    const val SET_COMMAND = "alarm.set"
    const val CANCEL_COMMAND = "alarm.cancel"
    const val LIST_COMMAND = "alarm.list"

    const val MAX_ENTRIES = 32
    const val MAX_LABEL_CHARS = 100
    const val DEFAULT_LABEL = "アラーム"
    /** Snooze length (plan: 5 minutes). */
    const val SNOOZE_MS = 5 * 60_000L
    /** Ringing auto-stops after this long. */
    const val RING_TIMEOUT_MS = 5 * 60_000L
    /**
     * On reschedule (boot / service start), alarms this
     * far in the past are dropped instead of ringing
     * stale; ones just missed still fire at once.
     */
    const val STALE_GRACE_MS = 15 * 60_000L
    /** Furthest future alarm accepted (about a year). */
    const val MAX_HORIZON_MS = 366L * 24 * 60 * 60_000L

    data class Entry(
        /** Stable id returned by alarm.set. */
        val id: String,
        /** Wall-clock trigger, epoch milliseconds. */
        val atMs: Long,
        val label: String = DEFAULT_LABEL
    )

    // -------------------------------------------------- validation

    /** Trimmed label, default when blank, null when invalid. */
    fun normalizeLabel(raw: String?): String? {
        val label = raw?.trim().orEmpty()
        if (label.isEmpty()) return DEFAULT_LABEL
        if (label.length > MAX_LABEL_CHARS) return null
        if (label.any { it.isISOControl() }) return null
        return label
    }

    fun validId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 64 &&
            id.none { it.isISOControl() || it == '\t' }

    // -------------------------------------------------- registry

    fun sorted(entries: List<Entry>): List<Entry> =
        entries.sortedWith(compareBy({ it.atMs }, { it.id }))

    /** Add or replace; unchanged when full and id is new. */
    fun upsert(entries: List<Entry>, entry: Entry): List<Entry> {
        val idx = entries.indexOfFirst { it.id == entry.id }
        if (idx >= 0) {
            return sorted(
                entries.toMutableList().also { it[idx] = entry }
            )
        }
        if (entries.size >= MAX_ENTRIES) return entries
        return sorted(entries + entry)
    }

    /**
     * Add or replace ignoring [MAX_ENTRIES] (record 83
     * #14-2): snooze re-registers an alarm that already
     * fired and left the registry, so a registry refilled
     * to the cap meanwhile must not silently drop it —
     * the old upsert returned the list unchanged while
     * the caller still scheduled the trigger, and the
     * snoozed alarm woke the screen 5 minutes later only
     * to be ignored as an unknown id. The cap stays an
     * alarm.set admission limit; the registry can exceed
     * it only by alarms that were already admitted and
     * fired (bounded by simultaneous fires), and [parse]
     * keeps them.
     */
    fun upsertForce(
        entries: List<Entry>, entry: Entry
    ): List<Entry> {
        val idx = entries.indexOfFirst { it.id == entry.id }
        if (idx >= 0) {
            return sorted(
                entries.toMutableList().also { it[idx] = entry }
            )
        }
        return sorted(entries + entry)
    }

    fun remove(entries: List<Entry>, id: String): List<Entry> =
        entries.filterNot { it.id == id }

    /**
     * Drop alarms that came due more than [STALE_GRACE_MS]
     * ago (device was off); keep just-missed ones so the
     * scheduler fires them immediately.
     */
    fun pruneStale(entries: List<Entry>, nowMs: Long): List<Entry> =
        entries.filter { it.atMs >= nowMs - STALE_GRACE_MS }

    // One escaped line per entry in ui prefs:
    //   id TAB atMs TAB label
    // Labels escape backslash / tab / CR / LF. Malformed
    // lines are skipped on parse so a corrupt pref cannot
    // wedge rescheduling.
    fun serialize(entries: List<Entry>): String =
        sorted(entries).joinToString("\n") { e ->
            listOf(e.id, e.atMs.toString(), escape(e.label))
                .joinToString("\t")
        }

    fun parse(text: String?): List<Entry> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (line in text.split("\n")) {
            val p = line.split("\t")
            if (p.size != 3) continue
            val id = p[0].trim()
            val atMs = p[1].trim().toLongOrNull() ?: continue
            val label = normalizeLabel(unescape(p[2])) ?: continue
            if (!validId(id) || atMs <= 0) continue
            if (out.any { it.id == id }) continue
            out.add(Entry(id, atMs, label))
            // No MAX_ENTRIES truncation here (#14-2): a
            // snooze saved via upsertForce may legitimately
            // put the registry over the admission cap, and
            // truncating on load would drop the
            // furthest-out alarm. The pref is our own
            // store; alarm.set still enforces the cap.
            if (out.size >= MAX_ENTRIES * 4) break
        }
        return sorted(out)
    }

    private fun escape(s: String): String = buildString {
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            else -> append(c)
        }
    }

    private fun unescape(s: String): String = buildString {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    't' -> append('\t')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    '\\' -> append('\\')
                    else -> { append(c); append(s[i + 1]) }
                }
                i += 2
            } else {
                append(c); i++
            }
        }
    }

    // -------------------------------------------------- invoke params

    sealed class SetRequest {
        data class Ok(val atMs: Long, val label: String) : SetRequest()
        data class Err(val error: String) : SetRequest()
    }

    /**
     * Parse alarm.set params. Numbers arrive as Double
     * from MiniJson (epoch ms fits exactly); Int/Long are
     * accepted too so other transports stay compatible.
     */
    fun parseSetParams(
        params: Map<String, Any?>, nowMs: Long
    ): SetRequest {
        val raw = params["at_epoch_ms"]
            ?: return SetRequest.Err("at_epoch_ms is required")
        val atMs = when (raw) {
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d != Math.floor(d)) {
                    return SetRequest.Err(
                        "at_epoch_ms must be an integer"
                    )
                }
                d.toLong()
            }
            else -> return SetRequest.Err(
                "at_epoch_ms must be an integer"
            )
        }
        if (atMs <= nowMs) {
            return SetRequest.Err("at_epoch_ms is in the past")
        }
        if (atMs > nowMs + MAX_HORIZON_MS) {
            return SetRequest.Err("at_epoch_ms is too far ahead")
        }
        val rawLabel = params["label"]
        if (rawLabel != null && rawLabel !is String) {
            return SetRequest.Err("label must be a string")
        }
        val label = normalizeLabel(rawLabel as String?)
            ?: return SetRequest.Err(
                "label must be at most $MAX_LABEL_CHARS characters"
            )
        return SetRequest.Ok(atMs, label)
    }

    /** alarm.cancel id, or null when missing/invalid. */
    fun parseCancelParams(params: Map<String, Any?>): String? {
        val id = (params["id"] as? String)?.trim() ?: return null
        return if (validId(id)) id else null
    }

    // -------------------------------------------------- specs / payloads

    fun setSpec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Set an alarm (or timer) that rings on this device " +
            "at the given time, even offline. Returns the alarm id.",
        "required" to linkedMapOf(
            "at_epoch_ms" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "Trigger time as epoch milliseconds " +
                    "(for a timer, now + duration)"
            )
        ),
        "optional" to linkedMapOf(
            "label" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Shown on screen and read aloud when it rings"
            )
        ),
        "timeout_ms" to 5000
    )

    fun cancelSpec(): Map<String, Any?> = linkedMapOf(
        "description" to "Cancel a pending alarm by id.",
        "required" to linkedMapOf(
            "id" to linkedMapOf(
                "type" to "string",
                "description" to "The id alarm.set returned"
            )
        ),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    fun listSpec(): Map<String, Any?> = linkedMapOf(
        "description" to "List pending alarms on this device.",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    fun entryPayload(entry: Entry): Map<String, Any?> = linkedMapOf(
        "id" to entry.id,
        "at_epoch_ms" to entry.atMs,
        "label" to entry.label
    )

    fun setPayload(entry: Entry): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "alarm" to entryPayload(entry)
    )

    fun errorPayload(error: String, nowMs: Long): Map<String, Any?> =
        linkedMapOf(
            "ok" to false,
            "error" to error,
            "now_epoch_ms" to nowMs
        )

    fun cancelPayload(id: String, removed: Boolean): Map<String, Any?> =
        linkedMapOf("ok" to true, "id" to id, "removed" to removed)

    fun listPayload(
        entries: List<Entry>, nowMs: Long
    ): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "now_epoch_ms" to nowMs,
        "alarms" to sorted(entries).map { entryPayload(it) }
    )

    // -------------------------------------------------- ringing policy

    /** Same alarm, 5 minutes from now (plan snooze). */
    fun snoozed(entry: Entry, nowMs: Long): Entry =
        entry.copy(atMs = nowMs + SNOOZE_MS)

    /**
     * Ringing queue (record 83 #14-2): alarms that fire
     * while another is ringing wait their turn instead
     * of replacing it. The old start path stopped the
     * first alarm as "replaced by new alarm" after its
     * entry had already left the registry, so two
     * alarms set for the same minute silently lost the
     * first. Pure state machine; GadgetRuntime owns the
     * sound/vibration/UI and calls [finish] when the
     * current ring stops, snoozes or times out, then
     * starts the returned next entry. Not thread-safe:
     * the runtime serializes every call under alarmLock.
     */
    class RingQueue {
        /** The alarm ringing now, or null. */
        var current: Entry? = null
            private set

        private val waiting = ArrayDeque<Entry>()

        /** Alarms waiting behind [current]. */
        val waitingCount: Int get() = waiting.size

        fun waitingIds(): List<String> = waiting.map { it.id }

        /**
         * A fired alarm arrives. Returns true when it
         * becomes [current] and should start ringing
         * now; false when it queued behind the current
         * ring (or was already current/waiting — a
         * duplicate fire for the same id never queues
         * twice).
         */
        fun offer(entry: Entry): Boolean {
            if (current?.id == entry.id) return false
            if (waiting.any { it.id == entry.id }) return false
            if (current == null) {
                current = entry
                return true
            }
            waiting.addLast(entry)
            return false
        }

        /**
         * The current ring ended (stop / snooze /
         * timeout). Promotes the longest-waiting alarm
         * to [current] and returns it so the caller can
         * start it; null when nothing waits.
         */
        fun finish(): Entry? {
            current = if (waiting.isEmpty()) {
                null
            } else {
                waiting.removeFirst()
            }
            return current
        }

        sealed class CancelResult {
            /** Was ringing; caller stops it, then [finish]. */
            data class Current(val entry: Entry) : CancelResult()
            /** Only waited; nothing audible to stop. */
            object Waiting : CancelResult()
            object Unknown : CancelResult()
        }

        /**
         * Cancel by id wherever it sits. Cancelling
         * [current] clears it here; the caller stops the
         * audible ring and calls [finish] to promote the
         * next waiting alarm.
         */
        fun cancel(id: String): CancelResult {
            if (current?.id == id) {
                val was = current!!
                current = null
                return CancelResult.Current(was)
            }
            val idx = waiting.indexOfFirst { it.id == id }
            if (idx >= 0) {
                waiting.removeAt(idx)
                return CancelResult.Waiting
            }
            return CancelResult.Unknown
        }

        fun isCurrent(id: String): Boolean = current?.id == id

        fun isWaiting(id: String): Boolean =
            waiting.any { it.id == id }

        /** Drop current + waiting (service stop). */
        fun clear(): Int {
            val n = waiting.size + if (current != null) 1 else 0
            current = null
            waiting.clear()
            return n
        }
    }

    /** What TTS says when the alarm rings. */
    fun spokenText(entry: Entry): String =
        if (entry.label == DEFAULT_LABEL) {
            "アラームです。"
        } else {
            "アラームです。${entry.label}"
        }

    // -------------------------------------------------- text / logs

    /** Masked log: label length only, never the label. */
    fun logLine(action: String, entry: Entry): String =
        "alarm: $action id=${entry.id} atMs=${entry.atMs} " +
            "labelLen=${entry.label.length}"

    /**
     * Settings row summary. [format] renders an epoch ms
     * as a short local date/time (caller owns timezone).
     */
    fun summary(
        entries: List<Entry>, format: (Long) -> String
    ): String {
        if (entries.isEmpty()) return "未登録（声で頼めます）"
        val next = sorted(entries).first()
        return "${entries.size}件・次は${format(next.atMs)}" +
            "（タップで一覧・取消）"
    }

    /** Full-screen list row subtitle. */
    fun listSubtitle(
        entry: Entry, format: (Long) -> String
    ): String = "${format(entry.atMs)}・タップで取消"
}

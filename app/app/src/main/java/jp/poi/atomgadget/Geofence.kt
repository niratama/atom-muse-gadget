package jp.poi.atomgadget

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM geofence reminder logic (0.18.12, record 71;
 * geofence.set/cancel/list invoke 0.18.17, record 77):
 * registry (de)serialization, haversine distance, the
 * entry/exit policy, and invoke-params parsing/specs. No Android types here so it can be
 * unit-tested on the JVM (app/test-geofence.sh);
 * GeofenceMonitor owns LocationManager, MainActivity owns
 * the registration UI, GadgetRuntime owns prefs + sending.
 *
 * Privacy split: centre coordinates are returned in
 * geofence.list/set responses (owner decision
 * 2026-12-26, matching the phone geofence), but never
 * written to logs; the canned text carries the
 * owner-chosen name, time and reminder text. Logs carry
 * distance band / accuracy / result only.
 *
 * Destination chat (0.20.42, record 148): an entry may
 * pin the chat its canned text goes to, so a reminder
 * registered for one conversation does not land in
 * whichever chat the device happens to have open when
 * it fires. [Entry.targetChatId] null = unspecified
 * (the chat open at fire time, the old behaviour),
 * "" = main chat, otherwise that side chat's UUID.
 * Logs carry only whether a target is pinned, never
 * the id itself beyond the short-prefix convention
 * used elsewhere — in fact not even that.
 */
object Geofence {

    const val SET_COMMAND = "geofence.set"
    const val CANCEL_COMMAND = "geofence.cancel"
    const val LIST_COMMAND = "geofence.list"

    const val MAX_NAME_CHARS = 32
    const val MAX_MESSAGE_CHARS = 120
    const val MAX_ENTRIES = 16
    /** Radius choices offered in the UI; 300 m is default. */
    val RADII_M = listOf(200, 300, 500)
    const val DEFAULT_RADIUS_M = 300
    /** Consecutive candidate fixes needed to fire. */
    const val CONFIRM_FIXES = 2
    /** Exit resets only beyond radius + this (hysteresis). */
    const val EXIT_MARGIN_M = 100.0
    /**
     * Accuracy credited toward entry is capped: the plan
     * formula is `distance - accuracy <= radius`, but an
     * unbounded accuracy (a coarse network fix claiming
     * +/-1 km) would fire from far outside. Crediting at
     * most 100 m keeps the early-fire benefit for station
     * GPS wobble without the far false-fire.
     */
    const val MAX_CREDITED_ACCURACY_M = 100.0
    /**
     * Fixes coarser than this (record 83 #8) are too
     * ambiguous to judge entry with: they neither count
     * as entry candidates nor break a candidate run.
     * Exit is exempt — it uses the uncapped accuracy, so
     * a coarse fix only exits when its whole error circle
     * is beyond radius + [EXIT_MARGIN_M].
     */
    const val MAX_FIX_ACCURACY_M = 300.0
    /**
     * Fixes older than this are stale cache (record 83
     * #8), not a current position: the far cadence is
     * 60 s, so a fix delivered more than 2 min after it
     * was taken must not fire, reset, or exit.
     */
    const val MAX_FIX_AGE_MS = 120_000L
    /** Near/far split for the subscription interval. */
    const val NEAR_DISTANCE_M = 1000.0

    /**
     * True when a fix's accuracy is unusable for entry
     * judgement: coarser than [MAX_FIX_ACCURACY_M], or
     * invalid (negative / NaN / infinite). No accuracy
     * reported (null) is not coarse; plain distance
     * applies, as before.
     */
    fun isCoarseFix(accuracyM: Double?): Boolean =
        accuracyM != null &&
            (!accuracyM.isFinite() || accuracyM < 0.0 ||
                accuracyM > MAX_FIX_ACCURACY_M)

    /** True when a fix is older than [MAX_FIX_AGE_MS]. */
    fun isStaleFix(ageMs: Long): Boolean =
        ageMs > MAX_FIX_AGE_MS

    /** Which crossing fires (record 143). */
    enum class Transition(val wire: String, val labelJa: String) {
        ENTER("enter", "入る"),
        EXIT("exit", "出る"),
        BOTH("both", "出入り");
        val firesOnEnter: Boolean get() = this != EXIT
        val firesOnExit: Boolean get() = this != ENTER
        companion object {
            fun fromWire(raw: String?): Transition? =
                entries.firstOrNull { it.wire == raw }
        }
    }

    data class Entry(
        /** Stable local id (timestamp/random hex). */
        val id: String,
        val name: String,
        /** Centre; device-local only, never logged/sent. */
        val latitude: Double,
        val longitude: Double,
        val radiusM: Int = DEFAULT_RADIUS_M,
        val message: String,
        /** Fire once, then auto-disable. */
        val once: Boolean = true,
        val enabled: Boolean = true,
        /** Confirmed inside (persisted; no re-fire until exit). */
        val inside: Boolean = false,
        /** Consecutive candidate fixes so far (not persisted
         *  across process death in spirit, but stored with
         *  the entry so state stays in one place). */
        val candidateCount: Int = 0,
        val transition: Transition = Transition.ENTER,
        /**
         * Pinned destination chat (record 148): null =
         * unspecified (chat open at fire time), "" =
         * main chat, otherwise a side-chat UUID.
         */
        val targetChatId: String? = null
    )

    // -------------------------------------------------- validation

    fun normalizeName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) return null
        if (name.any { it.isISOControl() }) return null
        return name
    }

    fun normalizeMessage(raw: String?): String? {
        val message = raw?.trim().orEmpty()
        if (message.isEmpty() ||
            message.length > MAX_MESSAGE_CHARS
        ) return null
        if (message.any { it.isISOControl() }) return null
        return message
    }

    fun validLatitude(v: Double): Boolean =
        v.isFinite() && v in -90.0..90.0

    fun validLongitude(v: Double): Boolean =
        v.isFinite() && v in -180.0..180.0

    fun validRadius(v: Int): Boolean = v in RADII_M

    private val CHAT_UUID_RE = Regex(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
            "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    )

    /** Wire name for the main chat as a pinned target. */
    const val TARGET_MAIN = "main"

    /**
     * A pinned target is null (unspecified), "" (main)
     * or a canonical lowercase UUID. Anything else is
     * not a destination this device can send to.
     */
    fun validTargetChatId(target: String?): Boolean =
        target == null || target.isEmpty() ||
            (CHAT_UUID_RE.matches(target) &&
                target == target.lowercase())

    /**
     * Normalize a chat_session_id invoke param (record
     * 148): absent/null = unspecified (null result,
     * [ok] true), "main" or "" = main chat (""), a UUID
     * (any case) = that side chat, lowercased. Returns
     * (ok, target); ok=false for anything else. Unlike
     * the settings paste path (SideChatId.normalize) no
     * extraction from surrounding text: invoke params
     * are machine-made, so strictness catches typos
     * instead of silently pinning the wrong chat.
     */
    fun normalizeTargetChatParam(
        raw: Any?
    ): Pair<Boolean, String?> = when (raw) {
        null -> true to null
        is String -> {
            val text = raw.trim()
            when {
                text.isEmpty() || text == TARGET_MAIN ->
                    true to ""
                CHAT_UUID_RE.matches(text) ->
                    true to text.lowercase()
                else -> false to null
            }
        }
        else -> false to null
    }

    /** Payload form of a target: null / "main" / UUID. */
    fun targetChatWire(target: String?): String? = when {
        target == null -> null
        target.isEmpty() -> TARGET_MAIN
        else -> target
    }

    /**
     * Registry-field form of a target: "" unspecified,
     * "main", or the UUID. Inverse of
     * [parseTargetChatField]; null when malformed.
     */
    fun targetChatField(target: String?): String =
        targetChatWire(target) ?: ""

    fun parseTargetChatField(
        field: String
    ): Pair<Boolean, String?> = when {
        field.isEmpty() -> true to null
        field == TARGET_MAIN -> true to ""
        CHAT_UUID_RE.matches(field) &&
            field == field.lowercase() -> true to field
        else -> false to null
    }

    /**
     * Chat a fire actually goes to: the pinned target
     * when set, else the chat open at fire time
     * ([currentChatId], "" = main). Resolved at fire
     * time and pinned onto the queued send, so a later
     * chat switch cannot move it (record 148).
     */
    fun resolveTargetChatId(
        entry: Entry, currentChatId: String
    ): String = entry.targetChatId ?: currentChatId

    /** True when the destination is pinned (not current). */
    fun hasPinnedTarget(entry: Entry): Boolean =
        entry.targetChatId != null

    /**
     * Destination choices for the edit dialog: current
     * chat (unspecified), main, then each known side
     * chat by name. [chats] is (name, id) pairs from
     * the imported list. A pinned target missing from
     * the list (chat deleted / list not imported yet)
     * still gets a row, labelled by short id, so
     * editing an entry cannot silently unpin it.
     */
    fun targetChoices(
        chats: List<Pair<String, String>>,
        pinned: String?
    ): List<Pair<String, String?>> {
        val out = ArrayList<Pair<String, String?>>()
        out.add("現在のチャット" to null)
        out.add("メイン" to "")
        val seen = HashSet<String>()
        for ((name, id) in chats) {
            if (id.isEmpty() || !seen.add(id)) continue
            out.add(name to id)
        }
        if (!pinned.isNullOrEmpty() && pinned !in seen) {
            out.add((pinned.take(8) + "…") to pinned)
        }
        return out
    }

    /**
     * Short destination label for the edit dialog /
     * list subtitle. [chatName] resolves a side-chat
     * UUID to its display name (null = unknown).
     */
    fun targetLabelJa(
        target: String?,
        chatName: (String) -> String? = { null }
    ): String = when {
        target == null -> "現在のチャット"
        target.isEmpty() -> "メイン"
        else -> chatName(target) ?: (target.take(8) + "…")
    }

    /** A fully validated entry, or null (UI shows a toast). */
    fun validated(
        id: String,
        name: String?,
        latitude: Double,
        longitude: Double,
        radiusM: Int,
        message: String?,
        once: Boolean,
        enabled: Boolean,
        inside: Boolean = false,
        candidateCount: Int = 0,
        transition: Transition = Transition.ENTER,
        targetChatId: String? = null
    ): Entry? {
        val n = normalizeName(name) ?: return null
        val m = normalizeMessage(message) ?: return null
        if (id.isEmpty() || !validLatitude(latitude) ||
            !validLongitude(longitude) || !validRadius(radiusM) ||
            !validTargetChatId(targetChatId)
        ) return null
        return Entry(
            id, n, latitude, longitude, radiusM, m,
            once, enabled, inside, candidateCount, transition,
            targetChatId
        )
    }

    // -------------------------------------------------- registry

    fun upsert(entries: List<Entry>, entry: Entry): List<Entry> {
        val idx = entries.indexOfFirst { it.id == entry.id }
        if (idx >= 0) {
            return entries.toMutableList().also { it[idx] = entry }
        }
        if (entries.size >= MAX_ENTRIES) return entries
        return entries + entry
    }

    fun remove(entries: List<Entry>, id: String): List<Entry> =
        entries.filterNot { it.id == id }

    // One escaped line per entry in ui prefs:
    //   id TAB enabled TAB once TAB inside TAB candidate
    //   TAB radius TAB lat TAB lon TAB name TAB message
    //   TAB transition TAB target-chat (records 143/148;
    //   legacy 10-field lines parse as ENTER +
    //   unspecified target, 11-field as unspecified)
    // Names/messages escape backslash / tab / CR / LF.
    // Malformed lines are skipped on parse so a corrupt
    // pref cannot wedge monitoring.
    fun serialize(entries: List<Entry>): String =
        entries.joinToString("\n") { e ->
            listOf(
                e.id,
                if (e.enabled) "1" else "0",
                if (e.once) "1" else "0",
                if (e.inside) "1" else "0",
                e.candidateCount.toString(),
                e.radiusM.toString(),
                e.latitude.toString(),
                e.longitude.toString(),
                escape(e.name),
                escape(e.message),
                e.transition.wire,
                targetChatField(e.targetChatId)
            ).joinToString("\t")
        }

    fun parse(text: String?): List<Entry> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (line in text.split("\n")) {
            val p = line.split("\t")
            if (p.size !in 10..12) continue
            val (targetOk, target) = if (p.size == 12) {
                parseTargetChatField(p[11].trim())
            } else {
                true to null
            }
            if (!targetOk) continue
            val entry = validated(
                id = p[0].trim(),
                name = unescape(p[8]),
                latitude = p[6].toDoubleOrNull() ?: continue,
                longitude = p[7].toDoubleOrNull() ?: continue,
                radiusM = p[5].toIntOrNull() ?: continue,
                message = unescape(p[9]),
                once = p[2].trim() == "1",
                enabled = p[1].trim() == "1",
                inside = p[3].trim() == "1",
                candidateCount = (p[4].toIntOrNull() ?: 0)
                    .coerceIn(0, CONFIRM_FIXES),
                transition = if (p.size >= 11) {
                    Transition.fromWire(p[10].trim())
                        ?: continue
                } else {
                    Transition.ENTER
                },
                targetChatId = target
            ) ?: continue
            if (out.any { it.id == entry.id }) continue
            out.add(entry)
            if (out.size >= MAX_ENTRIES) break
        }
        return out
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

    fun validId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 64 &&
            id.none { it.isISOControl() || it == '\t' }

    sealed class SetRequest {
        data class Ok(
            /** Existing id to update, or null for a new entry. */
            val id: String?,
            val name: String,
            val latitude: Double,
            val longitude: Double,
            val radiusM: Int,
            val message: String,
            val once: Boolean,
            val enabled: Boolean,
            val transition: Transition,
            /** Pinned destination; null = unspecified. */
            val targetChatId: String?
        ) : SetRequest()
        data class Err(val error: String) : SetRequest()
    }

    /**
     * Parse geofence.set params (0.18.17). Numbers arrive
     * as Double from MiniJson. Required: name, latitude,
     * longitude, message. Optional: id (update that entry,
     * resetting its inside/candidate state), radius_m
     * (200/300/500, default 300), once (default true),
     * enabled (default true), transition
     * (enter/exit/both, default enter; record 143),
     * chat_session_id (record 148: "main" or a side
     * chat UUID pins the destination; absent/null
     * leaves it unspecified = chat open at fire time).
     * An update replaces the whole entry, so omitting
     * chat_session_id on update unpins it.
     * Coordinates are accepted here because Muse looked
     * the place up; they are echoed in list/set payloads
     * (owner decision 2026-12-26) but never logged.
     */
    fun parseSetParams(params: Map<String, Any?>): SetRequest {
        val rawName = params["name"]
            ?: return SetRequest.Err("name is required")
        if (rawName !is String) {
            return SetRequest.Err("name must be a string")
        }
        val name = normalizeName(rawName)
            ?: return SetRequest.Err(
                "name must be 1-$MAX_NAME_CHARS characters"
            )
        val rawMessage = params["message"]
            ?: return SetRequest.Err("message is required")
        if (rawMessage !is String) {
            return SetRequest.Err("message must be a string")
        }
        val message = normalizeMessage(rawMessage)
            ?: return SetRequest.Err(
                "message must be 1-$MAX_MESSAGE_CHARS characters"
            )
        val latitude = (params["latitude"] as? Number)
            ?.toDouble()
            ?: return SetRequest.Err(
                "latitude is required and must be a number"
            )
        if (!validLatitude(latitude)) {
            return SetRequest.Err("latitude out of range")
        }
        val longitude = (params["longitude"] as? Number)
            ?.toDouble()
            ?: return SetRequest.Err(
                "longitude is required and must be a number"
            )
        if (!validLongitude(longitude)) {
            return SetRequest.Err("longitude out of range")
        }
        val radiusM = when (val raw = params["radius_m"]) {
            null -> DEFAULT_RADIUS_M
            is Number -> {
                val d = raw.toDouble()
                if (!d.isFinite() || d != Math.floor(d)) {
                    return SetRequest.Err(
                        "radius_m must be one of $RADII_M"
                    )
                }
                d.toInt()
            }
            else -> return SetRequest.Err(
                "radius_m must be one of $RADII_M"
            )
        }
        if (!validRadius(radiusM)) {
            return SetRequest.Err("radius_m must be one of $RADII_M")
        }
        val once = when (val raw = params["once"]) {
            null -> true
            is Boolean -> raw
            else -> return SetRequest.Err("once must be a boolean")
        }
        val enabled = when (val raw = params["enabled"]) {
            null -> true
            is Boolean -> raw
            else -> return SetRequest.Err(
                "enabled must be a boolean"
            )
        }
        val transition = when (val raw = params["transition"]) {
            null -> Transition.ENTER
            is String -> Transition.fromWire(raw.trim())
                ?: return SetRequest.Err(
                    "transition must be enter, exit or both"
                )
            else -> return SetRequest.Err(
                "transition must be enter, exit or both"
            )
        }
        val (targetOk, targetChatId) =
            normalizeTargetChatParam(params["chat_session_id"])
        if (!targetOk) {
            return SetRequest.Err(
                "chat_session_id must be \"main\" or a " +
                    "side chat UUID"
            )
        }
        val id = when (val raw = params["id"]) {
            null -> null
            is String -> raw.trim().takeIf { validId(it) }
                ?: return SetRequest.Err("id is invalid")
            else -> return SetRequest.Err("id must be a string")
        }
        return SetRequest.Ok(
            id, name, latitude, longitude, radiusM,
            message, once, enabled, transition, targetChatId
        )
    }

    /** geofence.cancel id, or null when missing/invalid. */
    fun parseCancelParams(params: Map<String, Any?>): String? {
        val id = (params["id"] as? String)?.trim() ?: return null
        return if (validId(id)) id else null
    }

    // -------------------------------------------------- specs / payloads

    fun setSpec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "Register an area reminder on this device: when " +
            "the owner crosses the circle boundary " +
            "(transition), the device sends a canned text " +
            "with the name and message to the pinned " +
            "destination chat (chat_session_id), or the " +
            "chat open on the device when unpinned. " +
            "Returns the entry id and centre coordinates.",
        "required" to linkedMapOf(
            "name" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Place name, up to $MAX_NAME_CHARS characters"
            ),
            "latitude" to linkedMapOf(
                "type" to "number",
                "description" to "Centre latitude"
            ),
            "longitude" to linkedMapOf(
                "type" to "number",
                "description" to "Centre longitude"
            ),
            "message" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Reminder text sent on crossing, up to " +
                    "$MAX_MESSAGE_CHARS characters"
            )
        ),
        "optional" to linkedMapOf(
            "id" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Update the entry with this id instead of " +
                    "creating a new one"
            ),
            "radius_m" to linkedMapOf(
                "type" to "integer",
                "description" to
                    "One of $RADII_M (default $DEFAULT_RADIUS_M)"
            ),
            "once" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "Fire once then disable (default true); " +
                    "false re-fires after each exit and re-entry"
            ),
            "enabled" to linkedMapOf(
                "type" to "boolean",
                "description" to
                    "Start monitoring at once (default true)"
            ),
            "transition" to linkedMapOf(
                "type" to "string",
                "description" to
                    "enter, exit or both (default enter)"
            ),
            "chat_session_id" to linkedMapOf(
                "type" to "string",
                "description" to
                    "Pin the destination chat: \"main\" " +
                    "or a side chat UUID. Omit to send " +
                    "to whichever chat is open on the " +
                    "device when it fires. Pin the chat " +
                    "this reminder belongs to when known"
            )
        ),
        "timeout_ms" to 5000
    )

    fun cancelSpec(): Map<String, Any?> = linkedMapOf(
        "description" to "Remove an area reminder by id.",
        "required" to linkedMapOf(
            "id" to linkedMapOf(
                "type" to "string",
                "description" to "The id geofence.set returned"
            )
        ),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    fun listSpec(): Map<String, Any?> = linkedMapOf(
        "description" to
            "List area reminders on this device, " +
            "including centre coordinates.",
        "required" to emptyMap<String, Any?>(),
        "optional" to emptyMap<String, Any?>(),
        "timeout_ms" to 5000
    )

    /**
     * Payload view of an entry. Centre coordinates are
     * included (owner decision 2026-12-26, record 143);
     * logs stay coordinate-free.
     */
    fun entryPayload(entry: Entry): Map<String, Any?> =
        linkedMapOf(
            "id" to entry.id,
            "name" to entry.name,
            "radius_m" to entry.radiusM,
            "message" to entry.message,
            "once" to entry.once,
            "enabled" to entry.enabled,
            "inside" to entry.inside,
            "transition" to entry.transition.wire,
            "chat_session_id" to
                targetChatWire(entry.targetChatId),
            "latitude" to entry.latitude,
            "longitude" to entry.longitude
        )

    fun setPayload(entry: Entry): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "geofence" to entryPayload(entry)
    )

    fun errorPayload(error: String): Map<String, Any?> =
        linkedMapOf("ok" to false, "error" to error)

    fun cancelPayload(id: String, removed: Boolean): Map<String, Any?> =
        linkedMapOf("ok" to true, "id" to id, "removed" to removed)

    fun listPayload(entries: List<Entry>): Map<String, Any?> =
        linkedMapOf(
            "ok" to true,
            "geofences" to entries.map { entryPayload(it) }
        )

    /** Masked log: name/message lengths only, no coords. */
    fun logLine(action: String, entry: Entry): String =
        "geofence: $action id=${entry.id} " +
            "nameLen=${entry.name.length} " +
            "messageLen=${entry.message.length} " +
            "radius=${entry.radiusM} once=${entry.once} " +
            "enabled=${entry.enabled} " +
            "transition=${entry.transition.wire} " +
            "target=${if (hasPinnedTarget(entry)) "pinned" else "current"}"

    // -------------------------------------------------- policy

    /** Great-circle distance in metres. */
    fun distanceM(
        lat1: Double, lon1: Double, lat2: Double, lon2: Double
    ): Double {
        val earthM = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * earthM * asin(min(1.0, sqrt(a)))
    }

    // Ordinal order doubles as log priority (FIRE highest).
    enum class Decision { NONE, EXIT, CANDIDATE, FIRE }

    data class Outcome(
        val entry: Entry,
        val decision: Decision,
        /** Crossing that fired, when decision is FIRE. */
        val fired: Transition? = null
    )

    /**
     * One fix against one entry (plan): entry candidate when
     * `distance - creditedAccuracy <= radius` (credit capped
     * at [MAX_CREDITED_ACCURACY_M]), confirmed after
     * [CONFIRM_FIXES] consecutive candidates.
     *
     * The cap is entry-only (record 83 #8). Exit and
     * candidate-run reset use the uncapped accuracy: exit
     * (re-arm) only when `distance - accuracy` is beyond
     * radius + [EXIT_MARGIN_M], i.e. the whole error circle
     * is outside, and a candidate run breaks only when the
     * whole error circle is beyond the radius. Applying the
     * cap to exit let a coarse network fix (distance 450 m,
     * accuracy 500 m, true position inside) exit in one shot
     * and re-fire a repeat reminder on the next GPS fixes,
     * and reset candidate runs the same way. A coarse fix
     * ([isCoarseFix]) is ignored for entry judgement
     * entirely — no candidate, no reset — but may still
     * exit on the uncapped certainty above, so leaving an
     * area on coarse fixes alone cannot stick `inside`.
     * An invalid accuracy (negative / NaN / infinite) is
     * treated as unbounded: it never exits or resets.
     *
     * On FIRE the returned entry is already inside=true and,
     * for once entries, enabled=false. The caller sends the
     * canned text; if the send is refused it should store
     * [rearmAfterRefused] instead so a later fix retries
     * (Wi-Fi may come back while still inside the area).
     */
    fun evaluate(
        entry: Entry, distanceM: Double, accuracyM: Double?
    ): Outcome {
        if (!entry.enabled) return Outcome(entry, Decision.NONE)
        // Uncapped accuracy for exit/reset certainty; no
        // accuracy reported = plain distance (0), invalid
        // accuracy = unbounded (never certain).
        val accuracy = when {
            accuracyM == null -> 0.0
            accuracyM.isFinite() && accuracyM >= 0.0 -> accuracyM
            else -> Double.POSITIVE_INFINITY
        }
        val credited = min(accuracy, MAX_CREDITED_ACCURACY_M)
        return when {
            entry.inside -> {
                if (distanceM - accuracy >
                    entry.radiusM + EXIT_MARGIN_M
                ) {
                    if (entry.transition.firesOnExit) {
                        Outcome(
                            entry.copy(
                                inside = false,
                                candidateCount = 0,
                                enabled = if (entry.once) false
                                else entry.enabled
                            ),
                            Decision.FIRE,
                            Transition.EXIT
                        )
                    } else {
                        Outcome(
                            entry.copy(
                                inside = false,
                                candidateCount = 0
                            ),
                            Decision.EXIT
                        )
                    }
                } else {
                    Outcome(entry, Decision.NONE)
                }
            }
            isCoarseFix(accuracyM) ->
                Outcome(entry, Decision.NONE)
            distanceM - credited <= entry.radiusM -> {
                val count = entry.candidateCount + 1
                if (count >= CONFIRM_FIXES) {
                    if (entry.transition.firesOnEnter) {
                        Outcome(
                            entry.copy(
                                inside = true,
                                candidateCount = 0,
                                enabled = if (entry.once) false
                                else entry.enabled
                            ),
                            Decision.FIRE,
                            Transition.ENTER
                        )
                    } else {
                        // Exit-only: confirm inside silently
                        // so the later exit can fire.
                        Outcome(
                            entry.copy(
                                inside = true,
                                candidateCount = 0
                            ),
                            Decision.NONE
                        )
                    }
                } else {
                    Outcome(
                        entry.copy(candidateCount = count),
                        Decision.CANDIDATE
                    )
                }
            }
            entry.candidateCount > 0 &&
                distanceM - accuracy > entry.radiusM -> Outcome(
                entry.copy(candidateCount = 0), Decision.NONE
            )
            else -> Outcome(entry, Decision.NONE)
        }
    }

    /**
     * State to store when a FIRE send was refused: retry
     * on later fixes. An enter fire retries from outside;
     * an exit fire retries from inside so the exit
     * judgement runs again.
     */
    fun rearmAfterRefused(
        entry: Entry, fired: Transition? = null
    ): Entry = entry.copy(
        enabled = true,
        inside = fired == Transition.EXIT,
        candidateCount = 0
    )

    /**
     * Re-arm entries whose queued fire send was dropped
     * before posting (record 83 #17): the fire had been
     * accepted into the send queue behind an in-flight
     * turn, so a once entry was already stored
     * enabled=false/inside=true; when Wi-Fi then died
     * and the queue was discarded, nothing re-armed it
     * and the one-shot reminder was lost for good.
     * Only entries still in exactly that fired state
     * are touched — an entry the owner edited,
     * re-enabled or deleted meanwhile is left alone,
     * as is a repeat (once=false) entry, which stays
     * enabled and re-fires on the next entry anyway.
     * Returns the updated registry and how many were
     * re-armed.
     */
    fun rearmDropped(
        entries: List<Entry>, droppedIds: Collection<String>
    ): Pair<List<Entry>, Int> {
        if (droppedIds.isEmpty()) return entries to 0
        val ids = droppedIds.toSet()
        var rearmed = 0
        val updated = entries.map { entry ->
            if (entry.id in ids && entry.once &&
                !entry.enabled &&
                // Fired state: enter leaves inside=true,
                // exit leaves inside=false (record 143).
                entry.inside == entry.transition.firesOnEnter
            ) {
                rearmed++
                rearmAfterRefused(
                    entry,
                    if (entry.transition.firesOnEnter) {
                        Transition.ENTER
                    } else {
                        Transition.EXIT
                    }
                )
            } else {
                entry
            }
        }
        return updated to rearmed
    }

    /**
     * Leave the near band only beyond this distance
     * (record 83 low): with a single 1 km threshold,
     * GPS/network fixes alternating around the boundary
     * flipped the band on every fix and the monitor
     * re-subscribed each time.
     */
    const val NEAR_EXIT_DISTANCE_M = 1200.0

    /**
     * Near-band membership with hysteresis: enter at
     * [NEAR_DISTANCE_M], leave only beyond
     * [NEAR_EXIT_DISTANCE_M]. [wasNear] is the band the
     * current subscription runs at (null = none yet,
     * judged by the enter threshold). No fix yet = far.
     */
    fun cadenceNear(
        nearestDistanceM: Double?, wasNear: Boolean?
    ): Boolean {
        val d = nearestDistanceM ?: return false
        return if (wasNear == true) {
            d <= NEAR_EXIT_DISTANCE_M
        } else {
            d <= NEAR_DISTANCE_M
        }
    }

    /**
     * Subscription cadence by nearest enabled area (plan):
     * far (>1 km, or no fix yet) 60 s / 100 m, near
     * 15 s / 25 m. Returns (minTimeMs, minDistanceM).
     * [wasNear] applies the [cadenceNear] hysteresis.
     */
    fun cadence(
        nearestDistanceM: Double?, wasNear: Boolean? = null
    ): Pair<Long, Float> =
        if (cadenceNear(nearestDistanceM, wasNear)) {
            15_000L to 25f
        } else {
            60_000L to 100f
        }

    // -------------------------------------------------- text / logs

    /** Canned text sent to Muse on crossing. */
    fun cannedText(
        entry: Entry,
        timeHhMm: String,
        fired: Transition = Transition.ENTER
    ): String {
        val verb = if (fired == Transition.EXIT) {
            "から出ました"
        } else {
            "に入りました"
        }
        return "エリアリマインダー『${entry.name}』$verb" +
            "（$timeHhMm）。リマインド: ${entry.message}"
    }

    /** Coarse distance band for logs; never exact/coords. */
    fun distanceBand(distanceM: Double): String = when {
        distanceM < 100 -> "<100m"
        distanceM < 300 -> "100-300m"
        distanceM < 500 -> "300-500m"
        distanceM < 1000 -> "500m-1km"
        distanceM < 3000 -> "1-3km"
        else -> ">3km"
    }

    /** Masked fix log: band/accuracy/state, no name/coords. */
    fun fixLogLine(
        provider: String?,
        nearestDistanceM: Double?,
        accuracyM: Double?,
        enabledCount: Int,
        decision: Decision
    ): String =
        "geofence: fix provider=$provider " +
            "band=${nearestDistanceM?.let { distanceBand(it) }} " +
            "accuracy=${accuracyM?.toInt()}m " +
            "enabled=$enabledCount decision=$decision"

    /** Masked fire log: name length only. */
    fun fireLogLine(entry: Entry, result: String): String =
        "geofence: fire nameLen=${entry.name.length} " +
            "radius=${entry.radiusM} once=${entry.once} " +
            "result=$result"

    /** Settings row summary. */
    fun summary(entries: List<Entry>): String {
        if (entries.isEmpty()) {
            return "未登録（タップで登録）"
        }
        val on = entries.count { it.enabled }
        return "${entries.size}件登録・有効${on}件（タップで一覧・編集）"
    }

    /**
     * Full-screen list row subtitle; no coordinates.
     * A pinned destination is named (record 148) so
     * the owner can see where the reminder will land
     * without opening the edit dialog; unspecified
     * stays unmentioned (the old current-chat form).
     */
    fun listSubtitle(
        entry: Entry,
        chatName: (String) -> String? = { null }
    ): String {
        val state = if (entry.enabled) "有効" else "無効"
        val once = if (entry.once) "一回だけ" else "毎回"
        val target = if (hasPinnedTarget(entry)) {
            "・送信先:" +
                targetLabelJa(entry.targetChatId, chatName)
        } else {
            ""
        }
        return "$state・${entry.transition.labelJa}・" +
            "半径${entry.radiusM}m・$once$target・" +
            "タップで編集・削除"
    }
}

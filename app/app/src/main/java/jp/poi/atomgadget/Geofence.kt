package jp.poi.atomgadget

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM geofence reminder logic (0.18.12, record 71):
 * registry (de)serialization, haversine distance, and the
 * entry/exit policy. No Android types here so it can be
 * unit-tested on the JVM (app/test-geofence.sh);
 * GeofenceMonitor owns LocationManager, MainActivity owns
 * the registration UI, GadgetRuntime owns prefs + sending.
 *
 * Privacy split (plan): the centre coordinates live only
 * on the device (registration dialog + local prefs). The
 * canned text sent to Muse carries the owner-chosen name,
 * time and reminder text, never coordinates. Logs carry
 * distance band / accuracy / result only.
 */
object Geofence {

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
    /** Near/far split for the subscription interval. */
    const val NEAR_DISTANCE_M = 1000.0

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
        val candidateCount: Int = 0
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
        candidateCount: Int = 0
    ): Entry? {
        val n = normalizeName(name) ?: return null
        val m = normalizeMessage(message) ?: return null
        if (id.isEmpty() || !validLatitude(latitude) ||
            !validLongitude(longitude) || !validRadius(radiusM)
        ) return null
        return Entry(
            id, n, latitude, longitude, radiusM, m,
            once, enabled, inside, candidateCount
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
                escape(e.message)
            ).joinToString("\t")
        }

    fun parse(text: String?): List<Entry> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Entry>()
        for (line in text.split("\n")) {
            val p = line.split("\t")
            if (p.size != 10) continue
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
                    .coerceIn(0, CONFIRM_FIXES)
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

    data class Outcome(val entry: Entry, val decision: Decision)

    /**
     * One fix against one entry (plan): entry candidate when
     * `distance - creditedAccuracy <= radius`, confirmed
     * after [CONFIRM_FIXES] consecutive candidates; exit
     * (re-arm) only beyond radius + [EXIT_MARGIN_M] on the
     * same credited measure, so boundary jitter neither
     * re-fires nor drops the inside state. A non-candidate
     * fix inside the hysteresis band breaks the consecutive
     * run but keeps `inside`.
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
        val credited = min(
            (accuracyM ?: 0.0).coerceAtLeast(0.0),
            MAX_CREDITED_ACCURACY_M
        )
        val effective = distanceM - credited
        return when {
            entry.inside -> {
                if (effective > entry.radiusM + EXIT_MARGIN_M) {
                    Outcome(
                        entry.copy(inside = false, candidateCount = 0),
                        Decision.EXIT
                    )
                } else {
                    Outcome(entry, Decision.NONE)
                }
            }
            effective <= entry.radiusM -> {
                val count = entry.candidateCount + 1
                if (count >= CONFIRM_FIXES) {
                    Outcome(
                        entry.copy(
                            inside = true,
                            candidateCount = 0,
                            enabled = if (entry.once) false
                            else entry.enabled
                        ),
                        Decision.FIRE
                    )
                } else {
                    Outcome(
                        entry.copy(candidateCount = count),
                        Decision.CANDIDATE
                    )
                }
            }
            entry.candidateCount > 0 -> Outcome(
                entry.copy(candidateCount = 0), Decision.NONE
            )
            else -> Outcome(entry, Decision.NONE)
        }
    }

    /** State to store when a FIRE send was refused: retry later. */
    fun rearmAfterRefused(entry: Entry): Entry =
        entry.copy(enabled = true, inside = false, candidateCount = 0)

    /**
     * Subscription cadence by nearest enabled area (plan):
     * far (>1 km, or no fix yet) 60 s / 100 m, near
     * 15 s / 25 m. Returns (minTimeMs, minDistanceM).
     */
    fun cadence(nearestDistanceM: Double?): Pair<Long, Float> =
        if (nearestDistanceM != null &&
            nearestDistanceM <= NEAR_DISTANCE_M
        ) {
            15_000L to 25f
        } else {
            60_000L to 100f
        }

    // -------------------------------------------------- text / logs

    /** Canned text sent to Muse on entry (plan wording). */
    fun cannedText(entry: Entry, timeHhMm: String): String =
        "エリアリマインダー『${entry.name}』に入りました" +
            "（$timeHhMm）。リマインド: ${entry.message}"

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

    /** Full-screen list row subtitle; no coordinates. */
    fun listSubtitle(entry: Entry): String {
        val state = if (entry.enabled) "有効" else "無効"
        val once = if (entry.once) "一回だけ" else "毎回"
        return "$state・半径${entry.radiusM}m・$once・" +
            "タップで編集・削除"
    }
}

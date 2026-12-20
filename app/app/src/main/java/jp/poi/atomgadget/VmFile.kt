package jp.poi.atomgadget

import java.security.MessageDigest

/**
 * VM file fetch over the Noise session (record 97 spike,
 * record 96 investigation, record 98 media tap plan):
 * GET /fs/raw/<path> with Range parts, as the SDK
 * documents (esp32/AGENTS.md "Requests to Muse's VM from
 * your code", linux/README "History and user-VM files").
 * Pure JVM so the path/range/cache rules are unit-tested;
 * the transport lives in WifiSession.
 *
 * Scope: media/document files under workspace/ only,
 * with a per-kind extension allowlist and size cap. The
 * path is validated before it ever reaches the wire so a
 * tag/link in chat text cannot turn this into a general
 * VM file reader (no .., no absolute paths, no
 * credential files, no svg/html script surface).
 */
object VmFileFetch {
    /** Debug spike target: a known small JPEG on the VM
     *  (240x240, ~7 KB, generated from screensaver.png).
     *  Committed in the repo so the file exists wherever
     *  the workspace is checked out. */
    const val SPIKE_PATH =
        "workspace/atom-gadget/avatar-anim/video/spike-test.jpg"

    /** One Range request for images/documents. The SDK
     *  linux example uses 64 KiB; 32 KiB keeps each reply
     *  well under the frame bound. */
    const val CHUNK_BYTES = 32 * 1024

    /** Range size for audio/video: fewer round trips on
     *  multi-MiB files, still at the SDK example size. */
    const val MEDIA_CHUNK_BYTES = 64 * 1024

    /** Spike cap (record 97): the debug fetch buffers in
     *  memory, so it stays at half the old 1 MiB pending
     *  bound. The media viewer streams to cache instead
     *  and uses [maxBytes]. */
    const val MAX_BYTES = 512 * 1024

    private val EXTENSIONS: Map<MediaKind, Set<String>> = mapOf(
        MediaKind.IMAGE to setOf("jpg", "jpeg", "png", "webp", "gif"),
        MediaKind.AUDIO to setOf(
            "mp3", "m4a", "aac", "wav", "ogg", "opus", "flac",
            "amr", "mp4"
        ),
        MediaKind.VIDEO to setOf(
            "mp4", "webm", "3gp", "mov", "mkv"
        ),
        MediaKind.TEXT to setOf("txt", "text", "log"),
        MediaKind.MARKDOWN to setOf("md", "markdown"),
        MediaKind.UNSUPPORTED to emptySet()
    )

    /** Extension allowlist for [kind] (lowercase, no dot). */
    fun extensionsFor(kind: MediaKind): Set<String> =
        EXTENSIONS[kind] ?: emptySet()

    /**
     * Per-kind size cap (record 98 defaults): image
     * 4 MiB, text/markdown 512 KiB, audio 16 MiB, video
     * 32 MiB. Enforced while streaming, so an oversized
     * file is refused without buffering it.
     */
    fun maxBytes(kind: MediaKind): Long = when (kind) {
        MediaKind.IMAGE -> 4L * 1024 * 1024
        MediaKind.AUDIO -> 16L * 1024 * 1024
        MediaKind.VIDEO -> 32L * 1024 * 1024
        MediaKind.TEXT, MediaKind.MARKDOWN -> 512L * 1024
        MediaKind.UNSUPPORTED -> 0L
    }

    /** Range request size for [kind]. */
    fun chunkBytes(kind: MediaKind): Int = when (kind) {
        MediaKind.AUDIO, MediaKind.VIDEO -> MEDIA_CHUNK_BYTES
        else -> CHUNK_BYTES
    }

    /**
     * True when [path] is a workspace-relative path safe
     * to request for [kind]: workspace/ prefix, no empty
     * / "." / ".." segments, no backslash or control
     * characters, extension on the kind allowlist.
     * Text/markdown accept each other's extensions (a
     * text/plain tag on a .md file, or the reverse, is
     * still just a document). Anything else is refused
     * locally, before the wire.
     */
    fun isAllowedPath(kind: MediaKind, path: String): Boolean {
        if (kind == MediaKind.UNSUPPORTED) return false
        if (path.length > 512) return false
        if (!path.startsWith("workspace/")) return false
        if (path.any { it == '\\' || it.code < 0x20 }) return false
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            return false
        }
        val ext = MediaRefs.extensionOf(path)
        val allowed = when (kind) {
            MediaKind.TEXT, MediaKind.MARKDOWN ->
                extensionsFor(MediaKind.TEXT) +
                    extensionsFor(MediaKind.MARKDOWN)
            else -> extensionsFor(kind)
        }
        return ext in allowed
    }

    /** Image-only form kept for the record 97 spike. */
    fun isAllowedPath(path: String): Boolean =
        isAllowedPath(MediaKind.IMAGE, path)

    /**
     * /fs/raw request path: percent-encode everything
     * except slashes and RFC 3986 unreserved characters
     * (SDK: "percent-encoded except for its slashes").
     * Callers validate with [isAllowedPath] first.
     */
    fun requestPath(path: String): String {
        val out = StringBuilder("/fs/raw/")
        for (byte in path.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 0xff
            val unreserved = c in 'A'.code..'Z'.code ||
                c in 'a'.code..'z'.code ||
                c in '0'.code..'9'.code ||
                c == '-'.code || c == '.'.code ||
                c == '_'.code || c == '~'.code ||
                c == '/'.code
            if (unreserved) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[c shr 4])
                out.append("0123456789ABCDEF"[c and 0x0f])
            }
        }
        return out.toString()
    }

    /** Range header value for [offset] .. offset+chunk-1. */
    fun rangeHeader(offset: Long, chunk: Int): String =
        "bytes=$offset-${offset + chunk - 1}"

    fun rangeHeader(offset: Int, chunk: Int = CHUNK_BYTES): String =
        rangeHeader(offset.toLong(), chunk)

    /** Parsed Content-Range: "bytes <start>-<end>/<total>"
     *  (total null when star), or the 416 form for a
     *  416 (start/end null). Null when unparseable. */
    data class ContentRange(
        val start: Long?,
        val end: Long?,
        val total: Long?
    )

    fun parseContentRange(value: String?): ContentRange? {
        if (value == null) return null
        val match = CONTENT_RANGE.matchEntire(value.trim())
            ?: return null
        val (range, total) = match.destructured
        val totalValue = if (total == "*") null
            else total.toLongOrNull() ?: return null
        if (range == "*") {
            return ContentRange(null, null, totalValue)
        }
        val dash = range.indexOf('-')
        val start = range.substring(0, dash).toLongOrNull()
            ?: return null
        val end = range.substring(dash + 1).toLongOrNull()
            ?: return null
        if (end < start) return null
        return ContentRange(start, end, totalValue)
    }

    private val CONTENT_RANGE =
        Regex("""bytes (\d+-\d+|\*)/(\d+|\*)""")

    /** Case-insensitive header lookup (NoiseEnvelope
     *  headers keep the server's casing). */
    fun header(
        headers: List<NoiseEnvelope.Header>, name: String
    ): String? = headers.firstOrNull {
        it.key.equals(name, ignoreCase = true)
    }?.value

    /**
     * Declared-kind vs served Content-Type agreement
     * (record 98: mismatch means do not open). A missing
     * type or octet-stream is neutral — the decoder is
     * the final judge — but a clearly different family
     * (text/html for an image, say) is refused. Text and
     * markdown accept each other's types, since servers
     * vary on .md.
     */
    fun contentTypeCompatible(
        kind: MediaKind, contentType: String?
    ): Boolean {
        if (contentType.isNullOrBlank()) return true
        val type = contentType.substringBefore(';')
            .trim().lowercase()
        if (type == "application/octet-stream") return true
        return when (kind) {
            MediaKind.IMAGE -> type.startsWith("image/") &&
                type != "image/svg+xml"
            MediaKind.AUDIO -> type.startsWith("audio/")
            MediaKind.VIDEO -> type.startsWith("video/")
            MediaKind.TEXT, MediaKind.MARKDOWN ->
                type == "text/plain" ||
                    type == "text/markdown" ||
                    type == "text/x-markdown"
            MediaKind.UNSUPPORTED -> false
        }
    }

    /** Cache key: SHA-256 of the path, hex. The path
     *  itself never appears in the cache directory. */
    fun cacheKey(path: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(path.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Cache file name: key + the (allowlisted) extension,
     *  which MediaPlayer/BitmapFactory sniffing prefers. */
    fun cacheFileName(path: String): String {
        val ext = MediaRefs.extensionOf(path)
        return if (ext.isEmpty()) cacheKey(path)
        else cacheKey(path) + "." + ext
    }
}

/**
 * Media cache LRU policy (record 98): private cacheDir
 * files, ~64 MiB total, oldest-modified evicted first,
 * the just-fetched file never evicted. Kept across chat
 * switches. Pure so the eviction order is unit-tested;
 * MainActivity does the file IO.
 */
object MediaCachePolicy {
    const val CAP_BYTES = 64L * 1024 * 1024

    data class Entry(
        val name: String,
        val sizeBytes: Long,
        val modifiedMs: Long
    )

    /** Names to delete so the rest fits [capBytes]. */
    fun selectEvictions(
        entries: List<Entry>,
        capBytes: Long = CAP_BYTES,
        keepName: String? = null
    ): List<String> {
        var total = entries.sumOf { it.sizeBytes }
        if (total <= capBytes) return emptyList()
        val evict = mutableListOf<String>()
        for (entry in entries.sortedBy { it.modifiedMs }) {
            if (total <= capBytes) break
            if (entry.name == keepName) continue
            evict.add(entry.name)
            total -= entry.sizeBytes
        }
        return evict
    }
}

/** Outcome classes for one VM file fetch (record 98):
 *  the viewer maps these to short error text + retry. */
enum class VmFetchStatus {
    OK, REFUSED, OFFLINE, HTTP_ERROR, TOO_LARGE, TIMEOUT,
    CANCELLED, TYPE_MISMATCH, IO_ERROR
}

/**
 * One finished fetch. [httpStatus] is the last HTTP
 * status seen (206 ranged, 200 whole-file, 416 at EOF);
 * [bytes] is what was written to the sink. No path or
 * file name is carried here, so logging an outcome
 * cannot leak one.
 */
data class VmFetchOutcome(
    val status: VmFetchStatus,
    val httpStatus: Int = -1,
    val bytes: Long = 0,
    val totalBytes: Long? = null,
    val chunks: Int = 0,
    val elapsedMs: Long = 0,
    /** Served Content-Type (spike diagnostics; not logged). */
    val contentType: String? = null
)

/** One fetched VM image in memory (record 97 spike).
 *  [status] is the last HTTP status seen; [totalBytes]
 *  comes from Content-Range when present. */
class VmFileResult(
    val bytes: ByteArray,
    val status: Int,
    val contentType: String?,
    val totalBytes: Long?,
    val chunks: Int,
    val elapsedMs: Long
)

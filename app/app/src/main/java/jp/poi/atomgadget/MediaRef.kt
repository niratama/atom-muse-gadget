package jp.poi.atomgadget

/**
 * Media references inside chat text (record 98 plan,
 * record 96 investigation): attachment tags the server
 * embeds in user rows ([image:<mime> <path>] and the
 * older [image:<path>], [file:<mime> <path>]) and
 * sandbox://workspace links Muse writes in
 * replies. Pure JVM so the parsing/classification rules
 * are unit-tested; fetching lives in WifiSession and the
 * chips/viewer in MainActivity.
 *
 * The original text is never rewritten for storage or
 * copy: [parse] only splits a display model (plain text
 * fragments + media refs) out of it. Tag-like strings
 * inside code fences / inline code are left as text, so
 * documentation about the tags does not turn into chips.
 */
enum class MediaKind {
    IMAGE, AUDIO, VIDEO, TEXT, MARKDOWN, UNSUPPORTED;

    /** Short Japanese chip/viewer label. */
    val labelJa: String
        get() = when (this) {
            IMAGE -> "写真"
            AUDIO -> "音声"
            VIDEO -> "動画"
            TEXT -> "テキスト"
            MARKDOWN -> "Markdown"
            UNSUPPORTED -> "未対応"
        }
}

/**
 * Which written form a ref came from. Kept only so the
 * diagnostic log can tell the server's tag forms apart
 * while the real shapes settle (record 102); the chip
 * itself does not branch on it.
 */
enum class MediaSource(val logName: String) {
    TAG_IMAGE("image"),
    TAG_AUDIO("audio"),
    TAG_VIDEO("video"),
    TAG_FILE("file"),
    MD_IMAGE_LINK("md-image"),
    MD_LINK("md-link"),
    BARE_SANDBOX("bare-sandbox")
}

/**
 * One media reference. [path] is VM-home-relative
 * (workspace/...) as written in the tag/link; [mime] is
 * the declared type for [file:...] tags and the current
 * [image:<mime> <path>] form, null for the other forms;
 * [label] is the Markdown alt/link label.
 */
data class MediaRef(
    val kind: MediaKind,
    val path: String,
    val mime: String? = null,
    val label: String? = null,
    val source: MediaSource = MediaSource.TAG_FILE
) {
    /** File name only, for the chip. */
    val basename: String
        get() = path.substringAfterLast('/')

    /**
     * True when a tap may fetch this ref: supported kind
     * and the path passes the workspace/extension rules
     * ([VmFileFetch.isAllowedPath]). Anything else renders
     * as a grey, non-tappable chip so an unrecognised
     * attachment form stays visible instead of vanishing.
     */
    val tappable: Boolean
        get() = kind != MediaKind.UNSUPPORTED &&
            VmFileFetch.isAllowedPath(kind, path)

    /**
     * One-line diagnostic for logcat (records 102/104,
     * while the server's tag/MIME/path shapes settle):
     * written form, classified kind, declared MIME,
     * extension, whether the path is workspace-relative,
     * the path's shape (segment count, first-segment
     * class from a fixed vocabulary, and the index of
     * the first "workspace" segment or -1), and
     * tappability. The actual path/filename are not
     * logged; the temporary path added in record 106
     * was removed in record 107 once the photo tag was
     * identified as [image:<mime> <path>]. The MIME is
     * sanitised to the token characters a real type
     * uses; anything else logs as invalid with its
     * length only.
     */
    fun diagnostic(): String {
        val ext = MediaRefs.extensionOf(path)
            .takeIf { it.isNotEmpty() && it.length <= 16 &&
                it.all { c -> c.isLetterOrDigit() } }
            ?: "-"
        val segments = path.split('/').filter { it.isNotEmpty() }
        val head = when {
            path.startsWith("/") -> "absolute"
            segments.firstOrNull() == "workspace" -> "workspace"
            segments.firstOrNull() == "user" -> "user"
            segments.firstOrNull() == "~" -> "tilde"
            segments.firstOrNull() == "." -> "dot"
            else -> "other"
        }
        return "media: ref source=${source.logName} " +
            "kind=$kind mime=${sanitisedMime()} ext=$ext " +
            "workspace=${path.startsWith("workspace/")} " +
            "segments=${segments.size} head=$head " +
            "workspaceSeg=${segments.indexOf("workspace")} " +
            "tappable=$tappable"
    }

    private fun sanitisedMime(): String {
        val value = mime ?: return "-"
        val type = value.substringBefore(';').trim()
        val ok = type.length in 3..64 &&
            type.count { it == '/' } == 1 &&
            type.all { c ->
                c.isLetterOrDigit() || c in "!#\$&^_.+-/"
            }
        return if (ok) type else "invalid(len=${value.length})"
    }
}

object MediaRefs {
    /** Display model: plain text + refs in order. */
    data class Parsed(val text: String, val refs: List<MediaRef>)

    /**
     * Refs to show as chips for a bubble. A voice-note
     * row carries its own audio attachment tag
     * ([file:audio/wav workspace/user/files/voice_note-…])
     * next to the transcript; on the user side that is
     * just the PTT input itself, so its chip is hidden
     * (owner decision, record 111). Assistant audio —
     * including a voice_note-named file Muse sends —
     * and every other user attachment (photo, video, a
     * differently named audio file) keep their chips.
     * The original text is untouched, so long-press
     * copy still carries the tag.
     */
    fun visibleRefs(
        refs: List<MediaRef>, fromUser: Boolean
    ): List<MediaRef> =
        if (!fromUser) refs
        else refs.filterNot { it.isVoiceNoteAudio() }

    private fun MediaRef.isVoiceNoteAudio(): Boolean {
        if (kind != MediaKind.AUDIO) return false
        val name = basename.lowercase()
        if (!name.startsWith("voice_note")) return false
        val rest = name.removePrefix("voice_note")
        return rest.startsWith("-") || rest.startsWith("_") ||
            rest.startsWith(".")
    }

    private val tagPattern =
        Regex("""\[(image|audio|video|file):([^\]\n]*)\]""")
    private val mdLinkPattern = Regex(
        """(!?)\[([^\]]*)\]\(\s*(sandbox://workspace/[^)\s]+)""" +
            """(?:\s+"[^"]*")?\s*\)"""
    )
    private val bareSandboxPattern =
        Regex("""sandbox://workspace/[^\s)\]]+""")

    /**
     * Split [text] into display text and media refs.
     * Tags and image links leave no text behind; a plain
     * sandbox link keeps its label in the text (it is
     * usually part of the sentence) and still gets a chip.
     */
    fun parse(text: String): Parsed {
        val out = StringBuilder()
        val refs = mutableListOf<MediaRef>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val atLineStart = i == 0 || text[i - 1] == '\n'
            when {
                // Code fence: copy verbatim through the
                // closing fence (or to the end).
                atLineStart && text.startsWith("```", i) -> {
                    val end = fenceEnd(text, i)
                    out.append(text, i, end)
                    i = end
                }
                // Inline code span: copy verbatim.
                c == '`' -> {
                    val end = inlineCodeEnd(text, i)
                    if (end > i) {
                        out.append(text, i, end)
                        i = end
                    } else {
                        out.append(c); i++
                    }
                }
                c == '!' || c == '[' -> {
                    val tag = if (c == '[') matchTag(text, i) else null
                    val link = if (tag == null) {
                        matchMdLink(text, i)
                    } else {
                        null
                    }
                    when {
                        tag != null -> {
                            refs.add(tag.first)
                            i = tag.second
                        }
                        link != null -> {
                            refs.add(link.first)
                            // Plain link: keep the label as
                            // prose. Image: alt goes to the
                            // chip only.
                            val label = link.first.label
                            if (!link.third && !label.isNullOrEmpty()) {
                                out.append(label)
                            }
                            i = link.second
                        }
                        else -> {
                            out.append(c); i++
                        }
                    }
                }
                c == 's' && text.startsWith("sandbox://", i) -> {
                    val bare = matchBareSandbox(text, i)
                    if (bare != null) {
                        refs.add(bare.first)
                        i = bare.second
                    } else {
                        out.append(c); i++
                    }
                }
                else -> {
                    out.append(c); i++
                }
            }
        }
        return Parsed(cleanText(out.toString()), refs)
    }

    /** End index (exclusive) of the fence starting at [start]. */
    private fun fenceEnd(text: String, start: Int): Int {
        var line = text.indexOf('\n', start)
        if (line < 0) return text.length
        line++
        while (line < text.length) {
            val next = text.indexOf('\n', line)
            val lineEnd = if (next < 0) text.length else next
            if (text.substring(line, lineEnd).trimStart()
                    .startsWith("```")
            ) {
                return if (next < 0) text.length else next + 1
            }
            if (next < 0) return text.length
            line = next + 1
        }
        return text.length
    }

    /** End of the inline code span at [start], or [start]. */
    private fun inlineCodeEnd(text: String, start: Int): Int {
        var run = 0
        while (start + run < text.length &&
            text[start + run] == '`'
        ) {
            run++
        }
        var i = start + run
        while (i < text.length) {
            if (text[i] == '`') {
                var close = 0
                while (i + close < text.length &&
                    text[i + close] == '`'
                ) {
                    close++
                }
                if (close == run) return i + close
                i += close
            } else {
                i++
            }
        }
        return start
    }

    /**
     * [image:<mime> <path>] (current server form,
     * record 107), older [image:<path>], and
     * [file:<mime> <path>] etc. at [start].
     */
    private fun matchTag(
        text: String, start: Int
    ): Pair<MediaRef, Int>? {
        val match = tagPattern.find(text, start) ?: return null
        if (match.range.first != start) return null
        val name = match.groupValues[1]
        val inside = match.groupValues[2].trim()
        if (inside.isEmpty() || inside.contains('[')) return null
        val ref = when (name) {
            "image" -> imageTagRef(inside)
            "audio" -> MediaRef(
                MediaKind.AUDIO, inside,
                source = MediaSource.TAG_AUDIO)
            "video" -> MediaRef(
                MediaKind.VIDEO, inside,
                source = MediaSource.TAG_VIDEO)
            else -> {
                // [file:<mime> <path>]: the path itself may
                // contain spaces, so only the first token
                // is the MIME type.
                val split = inside.indexOfFirst {
                    it == ' ' || it == '\t'
                }
                if (split <= 0) return null
                val mime = inside.substring(0, split).lowercase()
                val path = inside.substring(split + 1).trim()
                if (!mime.contains('/') || path.isEmpty()) {
                    return null
                }
                MediaRef(kindForMime(mime), path, mime = mime)
            }
        }
        return ref to match.range.last + 1
    }

    /**
     * Image tag ref. The server's current photo form is
     * [image:<mime> <path>] (observed on device,
     * record 107); the older [image:<path>] form is
     * kept. Only an image/... first token counts as the
     * MIME type, so an old-form path containing spaces
     * is not mistaken for one. The path itself may
     * contain spaces. A declared non-displayable image
     * type (e.g. image/svg+xml) classifies UNSUPPORTED,
     * matching [file:...]; without a MIME token the
     * tag alone classifies IMAGE as before.
     */
    private fun imageTagRef(inside: String): MediaRef {
        val split = inside.indexOfFirst {
            it == ' ' || it == '\t'
        }
        if (split > 0) {
            val mime = inside.substring(0, split).lowercase()
            val path = inside.substring(split + 1).trim()
            if (path.isNotEmpty() && isImageMimeToken(mime)) {
                return MediaRef(
                    kindForMime(mime), path, mime = mime,
                    source = MediaSource.TAG_IMAGE)
            }
        }
        return MediaRef(
            MediaKind.IMAGE, inside,
            source = MediaSource.TAG_IMAGE)
    }

    /** image/<token> with optional ;parameters. */
    private fun isImageMimeToken(value: String): Boolean {
        val type = value.substringBefore(';')
        if (!type.startsWith("image/")) return false
        val subtype = type.removePrefix("image/")
        return subtype.isNotEmpty() && subtype.all { c ->
            c.isLetterOrDigit() || c in "!#$&^_.+-"
        }
    }

    /**
     * ![alt](sandbox://workspace/...) / [label](sandbox://...)
     * at [start]. Third value: true for the image form.
     */
    private fun matchMdLink(
        text: String, start: Int
    ): Triple<MediaRef, Int, Boolean>? {
        val match = mdLinkPattern.find(text, start) ?: return null
        if (match.range.first != start) return null
        val isImage = match.groupValues[1] == "!"
        val label = match.groupValues[2].ifEmpty { null }
        val path = percentDecode(
            match.groupValues[3].removePrefix("sandbox://")
        )
        val kind = kindForExtension(extensionOf(path))
            ?: if (isImage) MediaKind.IMAGE
            else MediaKind.UNSUPPORTED
        return Triple(
            MediaRef(
                kind, path, label = label,
                source = if (isImage) {
                    MediaSource.MD_IMAGE_LINK
                } else {
                    MediaSource.MD_LINK
                }
            ),
            match.range.last + 1,
            isImage
        )
    }

    /** Bare sandbox://workspace/... URL at [start]. */
    private fun matchBareSandbox(
        text: String, start: Int
    ): Pair<MediaRef, Int>? {
        val match = bareSandboxPattern.find(text, start)
            ?: return null
        if (match.range.first != start) return null
        var url = match.value
        // Trailing sentence punctuation is not part of
        // the path.
        while (url.isNotEmpty() &&
            url.last() in ".,;:、。）」』"
        ) {
            url = url.dropLast(1)
        }
        if (url == "sandbox://workspace/") return null
        val path = percentDecode(url.removePrefix("sandbox://"))
        val kind = kindForExtension(extensionOf(path))
            ?: MediaKind.UNSUPPORTED
        return MediaRef(
            kind, path,
            source = MediaSource.BARE_SANDBOX
        ) to start + url.length
    }

    private fun cleanText(text: String): String = text
        .replace(Regex("""[ \t]+\n"""), "\n")
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()

    /** Lowercase extension without the dot, "" when none. */
    fun extensionOf(path: String): String =
        path.substringAfterLast('/', path)
            .substringAfterLast('.', "").lowercase()

    /**
     * Kind for a declared MIME type (record 98 table).
     * Only plaintext/markdown documents are supported;
     * pdf/zip/html/svg etc. stay UNSUPPORTED (no script
     * or markup execution surface on the device).
     */
    fun kindForMime(mime: String): MediaKind {
        val type = mime.substringBefore(';').trim().lowercase()
        return when {
            type in setOf(
                "image/jpeg", "image/png", "image/webp",
                "image/gif"
            ) -> MediaKind.IMAGE
            type.startsWith("audio/") -> MediaKind.AUDIO
            type.startsWith("video/") -> MediaKind.VIDEO
            type == "text/plain" -> MediaKind.TEXT
            type == "text/markdown" ||
                type == "text/x-markdown" -> MediaKind.MARKDOWN
            else -> MediaKind.UNSUPPORTED
        }
    }

    /**
     * Kind for a file extension, null when unknown.
     * ".mp4" is on both the audio and video allowlists
     * (audio/mp4 attachments exist); by extension alone
     * it classifies as video, whose player also handles
     * an audio-only file.
     */
    fun kindForExtension(ext: String): MediaKind? = when (ext) {
        in VmFileFetch.extensionsFor(MediaKind.IMAGE) ->
            MediaKind.IMAGE
        in VmFileFetch.extensionsFor(MediaKind.VIDEO) ->
            MediaKind.VIDEO
        in VmFileFetch.extensionsFor(MediaKind.AUDIO) ->
            MediaKind.AUDIO
        "txt", "text", "log" -> MediaKind.TEXT
        "md", "markdown" -> MediaKind.MARKDOWN
        else -> null
    }

    /**
     * Percent-decode a sandbox link path (UTF-8). A bare
     * "+" stays a plus (paths are not form-encoded);
     * malformed escapes pass through unchanged.
     */
    fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3)
                    .toIntOrNull(16)
                if (hex != null) {
                    bytes.add(hex.toByte())
                    i += 3
                    continue
                }
            }
            for (b in c.toString().toByteArray(Charsets.UTF_8)) {
                bytes.add(b)
            }
            i++
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }
}

/** Small pure formatters for the viewer (progress/time). */
object MediaFormat {
    /** "512 B" / "12.3 KiB" / "1.2 MiB". */
    fun bytes(count: Long): String = when {
        count < 1024 -> "$count B"
        count < 1024 * 1024 ->
            String.format("%.1f KiB", count / 1024.0)
        else -> String.format("%.1f MiB", count / 1048576.0)
    }

    /** "0:03" / "12:34" / "1:02:03" for playback times. */
    fun timeMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0) + 500) / 1000
        val sec = totalSec % 60
        val min = (totalSec / 60) % 60
        val hour = totalSec / 3600
        return if (hour > 0) {
            String.format("%d:%02d:%02d", hour, min, sec)
        } else {
            String.format("%d:%02d", min, sec)
        }
    }
}

/** Image downsampling arithmetic for the viewer. */
object ImageSample {
    /**
     * BitmapFactory inSampleSize (power of two) bringing
     * [width]x[height] within [maxWidth]x[maxHeight];
     * 1 when it already fits or bounds are unknown.
     */
    fun sampleSize(
        width: Int, height: Int, maxWidth: Int, maxHeight: Int
    ): Int {
        if (width <= 0 || height <= 0) return 1
        // Smallest power of two whose decoded size fits
        // the box (memory bound first; the panel is
        // 240x432, so anything near the box is sharp).
        var sample = 1
        while (width / sample > maxWidth ||
            height / sample > maxHeight
        ) {
            sample *= 2
        }
        return sample
    }
}

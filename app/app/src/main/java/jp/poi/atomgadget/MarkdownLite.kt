package jp.poi.atomgadget

/**
 * Lightweight Markdown renderer model for the media
 * viewer (record 98): headings, paragraphs, lists,
 * quotes, code fences, tables as monospace blocks, and
 * inline code/emphasis/link labels. No WebView and no
 * link navigation — links render as their label only, so
 * a fetched document cannot pull the device anywhere.
 * Pure JVM; MainActivity turns blocks into TextViews.
 */
object MarkdownLite {
    enum class BlockType {
        HEADING, PARAGRAPH, BULLET, NUMBERED, QUOTE,
        CODE, TABLE, RULE
    }

    data class Span(
        val text: String,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val code: Boolean = false,
        val strike: Boolean = false,
        val link: Boolean = false
    )

    /**
     * [level] is the heading level (1-6) or list indent
     * depth; [raw] carries code/table text verbatim,
     * other blocks carry styled [spans].
     */
    data class Block(
        val type: BlockType,
        val level: Int = 0,
        val spans: List<Span> = emptyList(),
        val raw: String = ""
    )

    private val headingPattern = Regex("""^(#{1,6})\s+(.*)$""")
    private val bulletPattern = Regex("""^(\s*)[-*+]\s+(.*)$""")
    private val numberedPattern =
        Regex("""^(\s*)(\d+)[.)]\s+(.*)$""")
    private val rulePattern = Regex("""^\s*(-{3,}|\*{3,}|_{3,})\s*$""")

    fun parse(markdown: String): List<Block> {
        val lines = markdown.replace("\r\n", "\n")
            .replace('\r', '\n').split('\n')
        val blocks = mutableListOf<Block>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> i++
                trimmed.startsWith("```") -> {
                    val body = mutableListOf<String>()
                    i++
                    while (i < lines.size &&
                        !lines[i].trim().startsWith("```")
                    ) {
                        body.add(lines[i]); i++
                    }
                    if (i < lines.size) i++ // closing fence
                    blocks.add(Block(
                        BlockType.CODE,
                        raw = body.joinToString("\n")
                    ))
                }
                headingPattern.matches(trimmed) -> {
                    val m = headingPattern.matchEntire(trimmed)!!
                    blocks.add(Block(
                        BlockType.HEADING,
                        level = m.groupValues[1].length,
                        spans = parseInline(
                            m.groupValues[2].trim()
                                .trimEnd('#').trim()
                        )
                    ))
                    i++
                }
                rulePattern.matches(line) -> {
                    blocks.add(Block(BlockType.RULE))
                    i++
                }
                trimmed.startsWith("|") -> {
                    val rows = mutableListOf<String>()
                    while (i < lines.size &&
                        lines[i].trim().startsWith("|")
                    ) {
                        rows.add(lines[i].trim()); i++
                    }
                    blocks.add(Block(
                        BlockType.TABLE,
                        raw = rows.joinToString("\n")
                    ))
                }
                trimmed.startsWith(">") -> {
                    val parts = mutableListOf<String>()
                    while (i < lines.size &&
                        lines[i].trim().startsWith(">")
                    ) {
                        parts.add(
                            lines[i].trim().removePrefix(">")
                                .trim()
                        )
                        i++
                    }
                    blocks.add(Block(
                        BlockType.QUOTE,
                        spans = parseInline(joinLines(parts))
                    ))
                }
                bulletPattern.matches(line) -> {
                    val m = bulletPattern.matchEntire(line)!!
                    blocks.add(Block(
                        BlockType.BULLET,
                        level = (m.groupValues[1].length / 2)
                            .coerceAtMost(3),
                        spans = parseInline(m.groupValues[2].trim())
                    ))
                    i++
                }
                numberedPattern.matches(line) -> {
                    val m = numberedPattern.matchEntire(line)!!
                    blocks.add(Block(
                        BlockType.NUMBERED,
                        level = (m.groupValues[1].length / 2)
                            .coerceAtMost(3),
                        spans = listOf(
                            Span(m.groupValues[2] + ". ")
                        ) + parseInline(m.groupValues[3].trim())
                    ))
                    i++
                }
                else -> {
                    val parts = mutableListOf<String>()
                    while (i < lines.size &&
                        lines[i].isNotBlank() &&
                        !startsBlock(lines[i])
                    ) {
                        parts.add(lines[i].trim()); i++
                    }
                    if (parts.isEmpty()) {
                        // A block starter the branches above
                        // did not claim (defensive): take the
                        // line as a paragraph so we progress.
                        parts.add(trimmed); i++
                    }
                    blocks.add(Block(
                        BlockType.PARAGRAPH,
                        spans = parseInline(joinLines(parts))
                    ))
                }
            }
        }
        return blocks
    }

    private fun startsBlock(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.startsWith("```") ||
            trimmed.startsWith("|") ||
            trimmed.startsWith(">") ||
            headingPattern.matches(trimmed) ||
            rulePattern.matches(line) ||
            bulletPattern.matches(line) ||
            numberedPattern.matches(line)
    }

    /**
     * Join wrapped paragraph lines: no space between
     * Japanese characters, one space otherwise.
     */
    private fun joinLines(parts: List<String>): String {
        val out = StringBuilder()
        for (part in parts) {
            if (part.isEmpty()) continue
            if (out.isNotEmpty()) {
                val prev = out[out.length - 1]
                val next = part[0]
                if (!(isJapanese(prev) && isJapanese(next))) {
                    out.append(' ')
                }
            }
            out.append(part)
        }
        return out.toString()
    }

    private fun isJapanese(c: Char): Boolean =
        c.code in 0x3000..0x30ff || c.code in 0x4e00..0x9fff ||
            c.code in 0xff00..0xffef

    /**
     * Inline spans: `code`, **bold**, __bold__, *italic*,
     * ~~strike~~, [label](url) as label only,
     * ![alt](url) as a bracketed note. Underscore italic
     * is deliberately not recognised (identifiers and
     * file names keep their underscores). Unmatched
     * markers stay literal.
     */
    fun parseInline(text: String): List<Span> {
        val spans = mutableListOf<Span>()
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                spans.add(Span(plain.toString()))
                plain.setLength(0)
            }
        }
        var i = 0
        while (i < text.length) {
            val rest = text.substring(i)
            when {
                rest.startsWith("`") -> {
                    val close = rest.indexOf('`', 1)
                    if (close > 1) {
                        flush()
                        spans.add(Span(
                            rest.substring(1, close), code = true
                        ))
                        i += close + 1
                    } else {
                        plain.append('`'); i++
                    }
                }
                rest.startsWith("**") || rest.startsWith("__") -> {
                    val marker = rest.substring(0, 2)
                    val close = rest.indexOf(marker, 2)
                    if (close > 2) {
                        flush()
                        spans.add(Span(
                            rest.substring(2, close), bold = true
                        ))
                        i += close + 2
                    } else {
                        plain.append(marker); i += 2
                    }
                }
                rest.startsWith("~~") -> {
                    val close = rest.indexOf("~~", 2)
                    if (close > 2) {
                        flush()
                        spans.add(Span(
                            rest.substring(2, close), strike = true
                        ))
                        i += close + 2
                    } else {
                        plain.append("~~"); i += 2
                    }
                }
                rest.startsWith("*") -> {
                    val close = rest.indexOf('*', 1)
                    if (close > 1) {
                        flush()
                        spans.add(Span(
                            rest.substring(1, close), italic = true
                        ))
                        i += close + 1
                    } else {
                        plain.append('*'); i++
                    }
                }
                rest.startsWith("![") || rest.startsWith("[") -> {
                    val link = matchInlineLink(rest)
                    if (link != null) {
                        flush()
                        spans.add(link.first)
                        i += link.second
                    } else {
                        plain.append(text[i]); i++
                    }
                }
                text[i] == '\\' && i + 1 < text.length &&
                    !text[i + 1].isLetterOrDigit() -> {
                    plain.append(text[i + 1]); i += 2
                }
                else -> {
                    plain.append(text[i]); i++
                }
            }
        }
        flush()
        return spans
    }

    /** [label](url) / ![alt](url) at the head of [rest]. */
    private fun matchInlineLink(rest: String): Pair<Span, Int>? {
        val image = rest.startsWith("![")
        val labelStart = if (image) 2 else 1
        val labelEnd = rest.indexOf("](", labelStart)
        if (labelEnd < 0) return null
        val urlEnd = rest.indexOf(')', labelEnd + 2)
        if (urlEnd < 0) return null
        val label = rest.substring(labelStart, labelEnd)
        val span = if (image) {
            Span(if (label.isEmpty()) "［画像］" else "［画像: $label］")
        } else {
            Span(label, link = true)
        }
        return span to urlEnd + 1
    }
}

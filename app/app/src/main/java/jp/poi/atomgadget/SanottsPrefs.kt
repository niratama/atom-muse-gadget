package jp.poi.atomgadget

/**
 * sanoTTS-jp spike (record 54): TTS engine preference and
 * sentence splitting. Pure JVM; covered by test-sanotts.sh.
 *
 * The native core speaks one segment at a time (<=350 ids /
 * <=44 morphemes; upstream v1.2.0 has no built-in splitter),
 * so replies are split on sentence-final punctuation and
 * synthesized sequentially. Segments still too long are
 * further split on commas; a segment that still exceeds
 * the native limit fails that segment only.
 */
object SanottsPrefs {
    const val ENGINE_SYSTEM = "system"
    const val ENGINE_SANOTTS = "sanotts"

    fun normalizeEngine(value: String?): String =
        if (value == ENGINE_SANOTTS) ENGINE_SANOTTS else ENGINE_SYSTEM

    fun nextEngine(current: String?): String =
        if (normalizeEngine(current) == ENGINE_SANOTTS) ENGINE_SYSTEM
        else ENGINE_SANOTTS

    fun labelFor(engine: String?): String =
        if (normalizeEngine(engine) == ENGINE_SANOTTS) "sanoTTS" else "システム"

    /**
     * Is the extracted copy of an asset still current
     * (record 83 low)? Existence + non-empty was not
     * enough: a future model/dictionary swap in a new
     * APK would keep serving the old extraction. The
     * stamp is the SHA-256 hex written next to the
     * extracted file at extraction time; current means
     * same length AND same hash as the bundled asset.
     */
    fun assetCurrent(
        extractedLength: Long,
        assetLength: Long,
        stamp: String?,
        assetHash: String
    ): Boolean =
        extractedLength > 0 && extractedLength == assetLength &&
            stamp != null && stamp == assetHash

    /** Native input cap is 512 UTF-8 bytes; stay well under. */
    const val MAX_SEGMENT_CHARS = 60

    /**
     * Halfwidth letters, digits and symbols are silently
     * dropped by the dictionary route (host-verified
     * 2026-12-15 for letters; user-reported for digits and
     * symbols, e.g. standalone numbers, "50%", "3.5"), while
     * fullwidth letters are read as letter names and kanji
     * numerals / kana are read normally. Normalize so
     * nothing vanishes:
     *
     * - Alphanumeric runs containing a letter ("AI", "MP3",
     *   "3D") -> fullwidth, spelled out as letter/digit names.
     * - Pure numbers -> kanji numerals ("12月17日" ->
     *   "十二月十七日", "8時" -> "八時", "2026年" ->
     *   "二千二十六年"), thousands commas removed, decimals
     *   as "三点五" (fraction digits read one by one),
     *   leading-zero runs read digit by digit in kana
     *   ("007" -> "ゼロゼロなな"), "8:30" -> "八時三十分".
     * - Symbols -> kana readings: "%" パーセント, "." 点
     *   (ドット between letters), "+" プラス, "-" マイナス
     *   / から (range), "/" スラッシュ, "=" イコール,
     *   currency prefixes moved after the amount
     *   ("¥500" -> "五百円"), etc. Sentence punctuation
     *   becomes fullwidth so pauses survive.
     *
     * sanoTTS path only: called from [splitSentences], which
     * only SanottsEngine uses. The system TTS path speaks the
     * original halfwidth text untouched.
     */
    fun normalizeForSpeech(text: String): String {
        val sb = StringBuilder(text.length)
        var pendingUnit: String? = null
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                // Alphanumeric run: fullwidth if it has a letter.
                ch in 'A'..'Z' || ch in 'a'..'z' -> {
                    var j = i
                    while (j < text.length &&
                        (text[j] in 'A'..'Z' || text[j] in 'a'..'z' ||
                            isDigit(text[j]))
                    ) j++
                    // Letter-first run may still be digit-led
                    // ("3D"); that case is handled below by
                    // looking ahead from the digit run.
                    for (k in i until j) sb.append(toFullwidth(text[k]))
                    i = j
                }
                isDigit(ch) -> {
                    // Digit-led alphanumeric run ("3D", "3DS"):
                    // fullwidth whole, like letter-led runs.
                    var j = i
                    var hasLetter = false
                    while (j < text.length &&
                        (text[j] in 'A'..'Z' || text[j] in 'a'..'z' ||
                            isDigit(text[j]))
                    ) {
                        if (!isDigit(text[j])) hasLetter = true
                        j++
                    }
                    if (hasLetter) {
                        for (k in i until j) sb.append(toFullwidth(text[k]))
                        // Consume a pending currency unit
                        // here too (record 83 #21): "$50kを
                        // 3人で" used to leak ドル onto the
                        // next pure number ("５０ｋを三ドル人
                        // で") or the sentence end.
                        pendingUnit?.let {
                            sb.append(it); pendingUnit = null
                        }
                        i = j
                    } else {
                        val (reading, next) = readNumber(text, i)
                        sb.append(reading)
                        pendingUnit?.let { sb.append(it); pendingUnit = null }
                        i = next
                    }
                }
                ch == '.' || ch == '．' -> {
                    val prev = if (i > 0) text[i - 1] else ' '
                    val next = if (i + 1 < text.length) text[i + 1] else ' '
                    when {
                        // ".5" with no integer part.
                        isDigit(next) && !isDigit(prev) &&
                            prev !in 'A'..'Z' && prev !in 'a'..'z' -> {
                            sb.append("ゼロ点")
                            var j = i + 1
                            while (j < text.length && isDigit(text[j])) {
                                sb.append(fractionDigit(text[j])); j++
                            }
                            // "$.5" pending unit lands after
                            // the amount, not at sentence end.
                            pendingUnit?.let {
                                sb.append(it); pendingUnit = null
                            }
                            i = j
                        }
                        // Version / decimal point after an
                        // alphanumeric run ("v0.17", "MP3.5").
                        isDigit(next) -> { sb.append("点"); i++ }
                        prev in 'A'..'Z' || prev in 'a'..'z' -> {
                            sb.append("ドット"); i++
                        }
                        else -> { sb.append("。"); i++ }
                    }
                }
                ch == '¥' || ch == '￥' || ch == '$' ||
                    ch == '€' || ch == '£' -> {
                    val unit = when (ch) {
                        '¥', '￥' -> "円"
                        '$' -> "ドル"
                        '€' -> "ユーロ"
                        else -> "ポンド"
                    }
                    if (i + 1 < text.length &&
                        (isDigit(text[i + 1]) ||
                            ((text[i + 1] == '.' ||
                                text[i + 1] == '．') &&
                                i + 2 < text.length &&
                                isDigit(text[i + 2])))
                    ) {
                        pendingUnit = unit
                    } else {
                        sb.append(unit)
                    }
                    i++
                }
                else -> {
                    sb.append(symbolReading(text, i))
                    i++
                }
            }
        }
        pendingUnit?.let { sb.append(it) }
        return sb.toString()
    }

    private fun toFullwidth(c: Char): Char = when (c) {
        in 'A'..'Z' -> 'Ａ' + (c - 'A')
        in 'a'..'z' -> 'ａ' + (c - 'a')
        in '０'..'９' -> c
        else -> '０' + (c - '0')
    }

    private fun isDigit(c: Char): Boolean =
        c in '0'..'9' || c in '０'..'９'

    private fun digitValue(c: Char): Int =
        if (c in '０'..'９') c - '０' else c - '0'

    /** Fraction digit: kanji, except zero read as ゼロ. */
    private fun fractionDigit(c: Char): String {
        val d = digitValue(c)
        return if (d == 0) "ゼロ" else "一二三四五六七八九"[d - 1].toString()
    }

    private val KANA_DIGITS = arrayOf(
        "ゼロ", "いち", "に", "さん", "よん",
        "ご", "ろく", "なな", "はち", "きゅう"
    )

    /** Kanji numeral for a digit string (no sign/decimal). */
    private fun kanjiNumber(digits: String): String {
        val trimmed = digits.trimStart('0')
        if (trimmed.isEmpty()) return "ゼロ"
        // Leading zero or very long: read digit by digit.
        if (digits.length > 1 && digits[0] == '0' ||
            trimmed.length > 12
        ) {
            return digits.map { KANA_DIGITS[it - '0'] }
                .joinToString("")
        }
        val groupUnits = arrayOf("", "万", "億", "兆")
        val placeUnits = arrayOf("", "十", "百", "千")
        val sb = StringBuilder()
        var rest = trimmed
        var group = 0
        val parts = mutableListOf<String>()
        while (rest.isNotEmpty()) {
            val take = minOf(4, rest.length)
            val chunk = rest.substring(rest.length - take)
            rest = rest.substring(0, rest.length - take)
            if (chunk.any { it != '0' }) {
                val cs = StringBuilder()
                for (idx in chunk.indices) {
                    val d = chunk[idx] - '0'
                    if (d == 0) continue
                    val place = chunk.length - 1 - idx
                    if (!(d == 1 && place > 0)) {
                        cs.append("一二三四五六七八九"[d - 1])
                    }
                    cs.append(placeUnits[place])
                }
                cs.append(groupUnits[group])
                parts.add(cs.toString())
            }
            group++
        }
        for (part in parts.asReversed()) sb.append(part)
        return sb.toString()
    }

    /**
     * Read a number at [start]: integer part (thousands
     * commas allowed), optional decimal fraction, and the
     * clock form H:MM[:SS]. Returns reading + next index.
     */
    private fun readNumber(text: String, start: Int): Pair<String, Int> {
        var j = start
        val intDigits = StringBuilder()
        while (j < text.length) {
            val c = text[j]
            when {
                isDigit(c) -> { intDigits.append('0' + digitValue(c)); j++ }
                // Thousands separator only as an exact
                // 3-digit group (record 83 #21): "1,2,3"
                // is a list (一、二、三), not 百二十三,
                // and "1,0000" is not a grouped number.
                (c == ',' || c == '，') && intDigits.isNotEmpty() &&
                    j + 3 < text.length &&
                    isDigit(text[j + 1]) && isDigit(text[j + 2]) &&
                    isDigit(text[j + 3]) &&
                    (j + 4 >= text.length ||
                        !isDigit(text[j + 4])) -> j++
                else -> break
            }
        }
        // Clock form: H:MM with two-digit minutes 00-59
        // and a non-digit terminator (record 83 #21):
        // "1:100" / "0:99" are not times and fall through
        // to number + コロン + number instead of a bogus
        // 一時十分ゼロ / ゼロ時九十九分.
        if (j < text.length && (text[j] == ':' || text[j] == '：') &&
            j + 2 < text.length && isDigit(text[j + 1]) &&
            isDigit(text[j + 2]) &&
            (j + 3 >= text.length || !isDigit(text[j + 3])) &&
            (intDigits.toString().toIntOrNull() ?: 99) <= 23 &&
            digitValue(text[j + 1]) * 10 +
                digitValue(text[j + 2]) <= 59
        ) {
            val minute = "${digitValue(text[j + 1])}${digitValue(text[j + 2])}"
            var next = j + 3
            // Zero-padded hour reads as the hour, not
            // digit by digit: "08:30" is 八時三十分,
            // not ゼロはち時三十分 (#21).
            var reading = kanjiNumber(
                intDigits.toString().trimStart('0').ifEmpty { "0" }
            ) + "時" +
                kanjiNumber(minute.trimStart('0').ifEmpty { "0" }) + "分"
            if (next + 2 < text.length &&
                (text[next] == ':' || text[next] == '：') &&
                isDigit(text[next + 1]) && isDigit(text[next + 2]) &&
                (next + 3 >= text.length ||
                    !isDigit(text[next + 3])) &&
                digitValue(text[next + 1]) * 10 +
                    digitValue(text[next + 2]) <= 59
            ) {
                val second =
                    "${digitValue(text[next + 1])}${digitValue(text[next + 2])}"
                reading += kanjiNumber(second.trimStart('0').ifEmpty { "0" }) + "秒"
                next += 3
            }
            return reading to next
        }
        var reading = kanjiNumber(intDigits.toString())
        // Decimal fraction: '.' or '．' followed by a digit.
        if (j + 1 < text.length &&
            (text[j] == '.' || text[j] == '．') && isDigit(text[j + 1])
        ) {
            val frac = StringBuilder("点")
            var k = j + 1
            while (k < text.length && isDigit(text[k])) {
                frac.append(fractionDigit(text[k])); k++
            }
            reading += frac.toString()
            j = k
        }
        return reading to j
    }

    /** Kana / fullwidth reading for a symbol at [i]. */
    private fun symbolReading(text: String, i: Int): String {
        val ch = text[i]
        val prev = if (i > 0) text[i - 1] else ' '
        val next = if (i + 1 < text.length) text[i + 1] else ' '
        return when (ch) {
            '%', '％' -> "パーセント"
            '+' -> "プラス"
            '-', '−' -> when {
                isDigit(prev) && isDigit(next) -> "から"
                isDigit(next) -> "マイナス"
                // "-.5" keeps its sign (record 83 #21):
                // it used to become "、ゼロ点五".
                (next == '.' || next == '．') &&
                    i + 2 < text.length &&
                    isDigit(text[i + 2]) -> "マイナス"
                prev in 'A'..'Z' || prev in 'a'..'z' -> "-"
                else -> "、"
            }
            '~', '〜', '～' -> "から"
            '/' -> "スラッシュ"
            '\\' -> "バックスラッシュ"
            '=' -> "イコール"
            '<' -> "しょうなり"
            '>' -> "だいなり"
            '≤' -> "以下"
            '≥' -> "以上"
            '≠' -> "ノットイコール"
            '×' -> "かける"
            '÷' -> "わる"
            '*' -> if (isDigit(prev) && isDigit(next)) "かける"
                else "アスタリスク"
            '&' -> "アンド"
            '@' -> "アットマーク"
            '#' -> "ハッシュ"
            '°', '℃' -> "度"
            '_' -> "アンダーバー"
            '|' -> "バー"
            '^' -> "ハット"
            '`' -> "バッククォート"
            '→' -> "矢印"
            ':' , '：' -> "コロン"
            ';', '；' -> "、"
            ',' , '，' -> "、"
            '!' -> "！"
            '?' -> "？"
            '(', '[', '{' -> "（"
            ')', ']', '}' -> "）"
            '"' -> "”"
            '\'' -> "’"
            else -> ch.toString()
        }
    }

    fun splitSentences(text: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        fun flush() {
            val s = cur.toString().trim()
            if (s.isNotEmpty()) out.add(s)
            cur.setLength(0)
        }
        for (ch in normalizeForSpeech(text)) {
            cur.append(ch)
            if (ch in "。！？!?") flush()
        }
        flush()
        // Second pass: hard-split overlong segments on commas,
        // then by length as a last resort.
        val result = mutableListOf<String>()
        for (seg in out) {
            var rest = seg
            while (rest.length > MAX_SEGMENT_CHARS) {
                // lastIndexOf's bound is inclusive, so
                // searching at MAX_SEGMENT_CHARS could
                // yield a 61-char segment (record 83 #21).
                val cut = rest.lastIndexOf(
                    '、', MAX_SEGMENT_CHARS - 1
                )
                var at = if (cut > 0) cut + 1
                    else MAX_SEGMENT_CHARS
                // Never split a UTF-16 surrogate pair:
                // a lone half would reach the native core
                // as a broken character.
                if (at < rest.length &&
                    rest[at - 1].isHighSurrogate() &&
                    rest[at].isLowSurrogate()
                ) {
                    at--
                }
                result.add(rest.substring(0, at).trim())
                rest = rest.substring(at).trim()
            }
            if (rest.isNotEmpty()) result.add(rest)
        }
        return result
    }
}

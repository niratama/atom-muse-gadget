package jp.poi.atomgadget

private var failures = 0
private var checks = 0

private fun check(name: String, cond: Boolean) {
    checks++
    if (!cond) { failures++; println("FAIL: $name") }
}

fun main() {
    // Engine preference normalization (unknown/voicevox -> system).
    check("normalize system",
        SanottsPrefs.normalizeEngine("system") == "system")
    check("normalize sanotts",
        SanottsPrefs.normalizeEngine("sanotts") == "sanotts")
    check("normalize null",
        SanottsPrefs.normalizeEngine(null) == "system")
    check("normalize voicevox falls back",
        SanottsPrefs.normalizeEngine("voicevox") == "system")
    check("next from system",
        SanottsPrefs.nextEngine("system") == "sanotts")
    check("next from sanotts",
        SanottsPrefs.nextEngine("sanotts") == "system")
    check("label sanotts", SanottsPrefs.labelFor("sanotts") == "sanoTTS")
    check("label system", SanottsPrefs.labelFor(null) == "システム")

    // Sentence splitting.
    check("empty", SanottsPrefs.splitSentences("").isEmpty())
    check("blank", SanottsPrefs.splitSentences("  ").isEmpty())
    check("one sentence",
        SanottsPrefs.splitSentences("今日は良い天気ですね。") ==
            listOf("今日は良い天気ですね。"))
    check("two sentences",
        SanottsPrefs.splitSentences("こんばんは。元気ですか？") ==
            listOf("こんばんは。", "元気ですか？"))
    check("no final punctuation",
        SanottsPrefs.splitSentences("こんばんは") == listOf("こんばんは"))
    check("exclamation",
        SanottsPrefs.splitSentences("すごい！本当？") ==
            listOf("すごい！", "本当？"))

    // Overlong segment splits on commas, each piece bounded.
    val long = "あ".repeat(50) + "、" + "い".repeat(50) + "。"
    val parts = SanottsPrefs.splitSentences(long)
    check("long splits", parts.size == 2)
    check("long bounded",
        parts.all { it.length <= SanottsPrefs.MAX_SEGMENT_CHARS })
    check("long keeps comma", parts[0].endsWith("、"))

    // No commas: hard length split.
    val hard = SanottsPrefs.splitSentences("う".repeat(130))
    check("hard splits", hard.size == 3)
    check("hard bounded",
        hard.all { it.length <= SanottsPrefs.MAX_SEGMENT_CHARS })
    check("hard lossless", hard.joinToString("") == "う".repeat(130))

    // Halfwidth Latin -> fullwidth (native core drops halfwidth
    // letters silently, reads fullwidth as letter names).
    check("latin upper to fullwidth",
        SanottsPrefs.normalizeForSpeech("AIとTTS") == "ＡＩとＴＴＳ")
    check("latin lower to fullwidth",
        SanottsPrefs.normalizeForSpeech("Wi-Fi") == "Ｗｉ-Ｆｉ")
    check("japanese unchanged",
        SanottsPrefs.normalizeForSpeech("今日は良い天気ですね。") ==
            "今日は良い天気ですね。")
    check("split normalizes latin",
        SanottsPrefs.splitSentences("AIです。") == listOf("ＡＩです。"))
    // Alphanumeric runs containing a letter convert whole,
    // digits included.
    check("alnum digit suffix to fullwidth",
        SanottsPrefs.normalizeForSpeech("MP3と3D") == "ＭＰ３と３Ｄ")
    check("alnum version dots to ten",
        SanottsPrefs.normalizeForSpeech("v0.17.1") == "ｖ０点十七点一")

    // Pure numbers -> kanji numerals (halfwidth digits are
    // dropped standalone / before symbols on device).
    check("date to kanji",
        SanottsPrefs.normalizeForSpeech("12月17日") == "十二月十七日")
    check("hour to kanji",
        SanottsPrefs.normalizeForSpeech("8時") == "八時")
    check("year to kanji",
        SanottsPrefs.normalizeForSpeech("2026年") == "二千二十六年")
    check("standalone number to kanji",
        SanottsPrefs.normalizeForSpeech("全部で50です") == "全部で五十です")
    check("thousands comma",
        SanottsPrefs.normalizeForSpeech("1,000円") == "千円")
    check("ten thousand",
        SanottsPrefs.normalizeForSpeech("10000円") == "一万円")
    check("zero",
        SanottsPrefs.normalizeForSpeech("0個") == "ゼロ個")
    check("leading zero digit by digit",
        SanottsPrefs.normalizeForSpeech("007") == "ゼロゼロなな")
    check("fullwidth digits to kanji",
        SanottsPrefs.normalizeForSpeech("５０％") == "五十パーセント")
    check("clock",
        SanottsPrefs.normalizeForSpeech("8:30") == "八時三十分")
    check("clock with seconds",
        SanottsPrefs.normalizeForSpeech("8:30:05") == "八時三十分五秒")

    // Decimals and symbols -> kana readings.
    check("percent",
        SanottsPrefs.normalizeForSpeech("50%") == "五十パーセント")
    check("decimal",
        SanottsPrefs.normalizeForSpeech("3.5倍") == "三点五倍")
    check("decimal percent",
        SanottsPrefs.normalizeForSpeech("3.5%") == "三点五パーセント")
    check("decimal leading zero fraction",
        SanottsPrefs.normalizeForSpeech("0.05") == "ゼロ点ゼロ五")
    check("decimal no integer part",
        SanottsPrefs.normalizeForSpeech(".5") == "ゼロ点五")
    check("negative",
        SanottsPrefs.normalizeForSpeech("-5度") == "マイナス五度")
    check("range hyphen",
        SanottsPrefs.normalizeForSpeech("3-5人") == "三から五人")
    check("range tilde",
        SanottsPrefs.normalizeForSpeech("3〜5人") == "三から五人")
    check("yen prefix",
        SanottsPrefs.normalizeForSpeech("¥500") == "五百円")
    check("dollar prefix",
        SanottsPrefs.normalizeForSpeech("$5") == "五ドル")
    check("plus plus",
        SanottsPrefs.normalizeForSpeech("C++") == "Ｃプラスプラス")
    check("slash",
        SanottsPrefs.normalizeForSpeech("A/B") == "ＡスラッシュＢ")
    check("dot between letters",
        SanottsPrefs.normalizeForSpeech("example.com") ==
            "ｅｘａｍｐｌｅドットｃｏｍ")
    check("sentence punctuation fullwidth",
        SanottsPrefs.normalizeForSpeech("本当?すごい!") == "本当？すごい！")
    check("split normalizes number and symbol",
        SanottsPrefs.splitSentences("50%です。3.5倍です。") ==
            listOf("五十パーセントです。", "三点五倍です。"))

    println("sanotts: $checks checks, failures=$failures")
    if (failures > 0) kotlin.system.exitProcess(1)
}

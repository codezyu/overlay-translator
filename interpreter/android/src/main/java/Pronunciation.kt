package app.interpreter.bili

import org.json.JSONObject

private val alzheimerDisease = Regex("""(?i)(?<![a-z])alzheimer(?:['’‘ʼ]s|s)?(?![a-z])(?:\s+disease(?![a-z])|\s*病)?""")
private val englishTerm = Regex("""[A-Za-z]+(?:['’‘ʼ-][A-Za-z]+)*""")
fun String.normalizedTerm() = lowercase().replace('’','\'').replace('‘','\'').replace('ʼ','\'')

// Also applied at playback so older scripts do not need another translation.
fun medicalReading(text: String) = alzheimerDisease.replace(text,"阿尔茨海默病")

fun pronunciation(text: String, reads: JSONObject?) = pronounceTerms(text,termReadings(text,reads))

internal fun pronounceTerms(text: String, words: Map<String,String>): String {
    val normalized = compactInitials(medicalReading(text))
    if (words.isEmpty()) return initialReading(normalized)
    // An approved full name wins over a shorter acronym inside that name.
    // A standalone AI always keeps the user's connected pronunciation.
    val whole = phrase.replace(normalized) {
        val key = it.value.normalizedTerm()
        if (key == "ai") it.value else words[key] ?: it.value
    }
    return englishTerm.replace(initialReading(whole)) { match ->
        val term = match.value.normalizedTerm()
        words[term] ?: words[term.removeSuffix("'s")] ?: Regex("[A-Za-z]+").replace(match.value) {
            words[it.value.lowercase()] ?: it.value
        }
    }
}

private const val digits = "零一二三四五六七八九"
private val percent = Regex("""([+＋−-]?)([0-9]+)(?:[.．]([0-9]+))?\s*[%％]""")
private val percentRange = Regex("""([0-9](?:\s*[%％])?)\s*[-–—~～]\s*(?=[0-9]+(?:[.．][0-9]+)?\s*[%％])""")
private fun cardinal(n: Long): String {
    if (n < 10) return digits[n.toInt()].toString()
    val (unit,word) = when {
        n >= 100000000 -> 100000000L to "亿"
        n >= 10000 -> 10000L to "万"
        n >= 1000 -> 1000L to "千"
        n >= 100 -> 100L to "百"
        else -> 10L to "十"
    }
    val rest = n % unit
    val prefix = if (n < 20) "" else cardinal(n/unit)
    return prefix + word + if (rest == 0L) "" else (if (rest < unit/10) "零" else "") +
        (if (rest in 10L..19L && unit <= 1000) "一" else "") + cardinal(rest)
}

fun percentReading(text: String): String {
    if ('%' !in text && '％' !in text) return text
    val ranges = percentRange.replace(text) { m ->
        val left = m.groupValues[1]
        left + (if (left.last().isDigit()) "%" else "") + "到"
    }
    return percent.replace(ranges) { m ->
        val (sign,number,fraction) = m.destructured
        val prefix = when (sign) { "-", "−" -> "负"; "+", "＋" -> "正"; else -> "" }
        val whole = number.toLongOrNull()?.let(::cardinal) ?: number.map { digits[it-'0'] }.joinToString("")
        prefix + "百分之" + whole + if (fraction.isEmpty()) "" else "点" + fraction.map { digits[it-'0'] }.joinToString("")
    }
}

private val phrase = Regex("""[A-Za-z]+(?:['’‘ʼ-][A-Za-z]+)*(?:[ \t]+[A-Za-z]+(?:['’‘ʼ-][A-Za-z]+)*)*""")
private val letters = "诶 比 西 迪 伊 艾弗 吉 艾尺 艾 杰 开 艾勒 艾姆 恩 欧 皮 丘 阿尔 艾斯 提 优 维 达不溜 艾克斯 歪 贼".split(" ")
private val commonTerms = mapOf("iphone" to "苹果手机","ai" to "诶艾","open ai" to "欧盆诶艾","openai" to "欧盆诶艾",
    "chatgpt" to "恰特吉皮提","san francisco" to "旧金山","san francisco public library" to "旧金山公共图书馆",
    "berkeley public library" to "伯克利公共图书馆","google" to "谷歌","steve jobs" to "史蒂夫乔布斯")

internal fun knownInitialPhrase(text: String): String = phrase.replace(text) {
    val name = it.value.normalizedTerm()
    if (name.endsWith(" ai")) commonTerms[name] ?: it.value else it.value
}

private val mandarinTerms = mapOf(
    "python" to "派森", "github" to "吉特哈布", "youtube" to "油管", "facebook" to "脸书",
    "microsoft" to "微软", "apple" to "苹果", "amazon" to "亚马逊", "tesla" to "特斯拉",
    "nvidia" to "英伟达", "android" to "安卓", "windows" to "视窗", "deepseek" to "深度求索",
    "bitcoin" to "比特币", "blockchain" to "区块链", "internet" to "互联网",
    "economics" to "经济学", "macroeconomics" to "宏观经济学", "microeconomics" to "微观经济学",
    "economy" to "经济", "inflation" to "通货膨胀", "deflation" to "通货紧缩",
    "machine learning" to "机器学习", "artificial intelligence" to "人工智能",
    "deep learning" to "深度学习", "large language model" to "大语言模型",
    "silicon valley" to "硅谷", "new york" to "纽约", "wall street" to "华尔街",
    "hello" to "哈喽", "world" to "沃尔德", "pro" to "普若", "max" to "麦克斯"
)

fun englishPhrases(text: String) = phrase.findAll(text).map { it.value }
fun readEnglish(text: String, lookup: (String) -> String?): String = phrase.replace(initialReading(text)) { m ->
    val term = m.value.normalizedTerm()
    lookup(term) ?: commonTerms[term] ?: mandarinTerms[term] ?: englishTerm.replace(m.value) { w ->
        val key = w.value.normalizedTerm()
        lookup(key) ?: commonTerms[key] ?: mandarinTerms[key] ?: key.filter { it in 'a'..'z' }.map { letters[it-'a'] }.joinToString("")
    }
}

// Bilingual models retain unfamiliar words. Reuse model-supplied readings for
// cached subtitles too, including possessives and terms directly beside digits.
fun mixedReading(text:String,lookup:(String)->String?):String {
    fun known(term:String):String? {
        val key = term.normalizedTerm().removeSuffix("'s")
        return lookup(key)?.takeIf { it.isNotBlank() } ?: commonTerms[key]
    }
    return phrase.replace(initialReading(text)) { span ->
        known(span.value) ?: englishTerm.replace(span.value) { word -> known(word.value) ?: word.value }
    }
}

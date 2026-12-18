package app.interpreter.bili

import org.json.JSONObject

private val alzheimerDisease = Regex("""(?i)(?<![a-z])alzheimer(?:['’‘ʼ]s|s)?(?![a-z])(?:\s+disease(?![a-z])|\s*病)?""")
private val englishTerm = Regex("""[A-Za-z]+(?:['’‘ʼ-][A-Za-z]+)*""")
private fun String.normalizedTerm() = lowercase().replace('’','\'').replace('‘','\'').replace('ʼ','\'')

// Also applied at playback so older scripts do not need another translation.
fun medicalReading(text: String) = alzheimerDisease.replace(text,"阿尔茨海默病")

fun pronunciation(text: String, reads: JSONObject?): String {
    val normalized = medicalReading(text)
    if (reads == null) return normalized
    val words = mutableMapOf<String,String>()
    for (key in reads.keys()) {
        val value = reads.optString(key).trim()
        if (value.length in 1..60 && value.all { it in '一'..'鿿' || it == ' ' })
            words[key.normalizedTerm()] = value
    }
    return englishTerm.replace(normalized) { match ->
        val term = match.value.normalizedTerm()
        words[term] ?: words[term.removeSuffix("'s")] ?: Regex("[A-Za-z]+").replace(match.value) {
            words[it.value.lowercase()] ?: it.value
        }
    }
}

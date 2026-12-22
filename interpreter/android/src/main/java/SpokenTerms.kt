package app.interpreter.bili

import org.json.JSONObject

// Keep the displayed subtitle intact. Engines often insert silence at a space
// or full stop between initials, or read the two syllables as unrelated words.
private val spacedInitials = Regex("""(?<![A-Za-z])(?:[A-Z][\s\p{Zs}·.]+){1,7}[A-Z](?![A-Za-z])""")
private val aiInitials = Regex("""(?<![A-Za-z])A(?:[\s\p{Zs}·.]*?)I(?![A-Za-z])""",RegexOption.IGNORE_CASE)
private val aiSyllables = Regex("""[诶欸埃][\s\p{Zs}·]*[爱艾]""")
private const val AI_READING = "诶艾"

internal fun compactInitials(text: String) = spacedInitials.replace(text) { match ->
    match.value.filter { it in 'A'..'Z' }
}

internal fun initialReading(text: String): String {
    val compact = compactInitials(text)
    if (!aiInitials.containsMatchIn(compact)) return compact
    return aiInitials.replace(knownInitialPhrase(compact),AI_READING)
}

// Some previously stored readings are already Chinese. Only change an old
// phonetic rendering if the displayed subtitle actually contained the acronym.
// Keep initialisms available for the personal model's phoneme tokenizer.
internal fun personalReading(text: String): String {
    val compact = compactInitials(percentReading(medicalReading(text)))
    return aiInitials.replace(compact,"AI")
}

internal fun playbackTerms(display: String, speech: String): String {
    if (display.none { it in 'a'..'z' || it in 'A'..'Z' }) return speech
    val compact = initialReading(speech)
    return if (aiInitials.containsMatchIn(display)) aiSyllables.replace(compact,AI_READING) else compact
}

internal fun termReadings(display: String, reads: JSONObject?): Map<String,String> {
    if (reads == null) return emptyMap()
    val text = compactInitials(display).normalizedTerm()
    return buildMap {
        for (raw in reads.keys()) {
            val key = compactInitials(raw.trim()).normalizedTerm()
            if (key.isBlank() || key.length > 100 || key !in text || key.none { it in 'a'..'z' }) continue
            val value = (reads.opt(raw) as? String)?.trim()?.replace(" ","") ?: continue
            if (value.length in 1..60 && value.all { it in '一'..'鿿' }) put(key,value)
        }
    }
}

// One owner per script, fed only in publication order. A later concurrent
// response cannot change a pronunciation that was already used in the video.
internal class SpokenTerms {
    private val known = mutableMapOf<String,String>()
    fun apply(row: RenderedCue): RenderedCue {
        if (row.text.none { it in 'a'..'z' || it in 'A'..'Z' }) return row
        for ((key,value) in row.terms) known.putIfAbsent(key,value)
        val spoken = pronounceTerms(row.text,known)
        return if (row.spoken == spoken) row else row.copy(spoken=spoken)
    }
}

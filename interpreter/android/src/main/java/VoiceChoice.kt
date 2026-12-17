package app.interpreter.bili

// Null identifiers follow the system engine and its Chinese locale default respectively.
data class VoiceChoice(val engine: String? = null, val name: String? = null) {
    fun inEngine(packageName: String?) =
        if (engine == packageName) this else VoiceChoice(packageName)

    fun availableIn(names: Collection<String>): VoiceChoice =
        if (name in names) this else copy(name = null)
}

fun isChineseVoice(language: String): Boolean =
    language.lowercase() in setOf("zh", "zho", "chi", "cmn", "yue", "wuu", "nan", "hak")

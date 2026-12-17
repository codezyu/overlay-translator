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

// 本地音色包在 engine 里用 "local:<packId>" 表示，name 是说话人编号（字符串）。
const val LOCAL_ENGINE_PREFIX = "local:"

fun localEngine(packId: String): String = LOCAL_ENGINE_PREFIX + packId

fun localPackId(engine: String?): String? =
    engine?.takeIf { it.startsWith(LOCAL_ENGINE_PREFIX) }?.removePrefix(LOCAL_ENGINE_PREFIX)

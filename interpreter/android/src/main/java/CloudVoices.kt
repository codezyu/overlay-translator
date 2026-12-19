package app.interpreter.bili

// The numeric id is persisted in RoleMemory. Never renumber it when the menu changes.
data class CloudVoice(val sid: Int, val wireId: String, val name: String, val gender: VoiceType) {
    val label get() = "$name · ${gender.title}"
}

enum class CloudProvider(
    val engine: String, val title: String, val model: String, val limit: Int, val voices: List<CloudVoice>
) {
    DEEPSEEK("cloud:deepseek", "DeepSeek", "DeepSeek TTS", 1000, listOf(
        CloudVoice(1, "tide", "暗潮", VoiceType.M),
        CloudVoice(2, "stella", "海星", VoiceType.F)
    )),
    MIMO("cloud:mimo", "小米 MiMo", "mimo-v2.5-tts", 500, listOf(
        CloudVoice(1, "白桦", "白桦", VoiceType.M),
        CloudVoice(2, "苏打", "苏打", VoiceType.M),
        CloudVoice(3, "茉莉", "茉莉", VoiceType.F),
        CloudVoice(4, "冰糖", "冰糖", VoiceType.F)
    )),
    TENCENT("cloud:tencent", "腾讯云 TokenHub", "tenlai-tts-v1.0", 100, listOf(
        CloudVoice(403021, "403021", "云大岩 · 稳重", VoiceType.M),
        CloudVoice(403015, "403015", "云大渊 · 宽厚", VoiceType.M),
        CloudVoice(403010, "403010", "云嘉和 · 温和", VoiceType.M),
        CloudVoice(403012, "403012", "云嘉辉 · 解说", VoiceType.M),
        CloudVoice(403018, "403018", "云佳宁 · 柔和", VoiceType.F),
        CloudVoice(403017, "403017", "云嘉言 · 干练", VoiceType.F),
        CloudVoice(403011, "403011", "云嘉瑜 · 解说", VoiceType.F)
    )),
    ALIYUN("cloud:aliyun", "阿里云百炼", "qwen3-tts-flash", 600, listOf(
        CloudVoice(1, "Eldric Sage", "沧明子 · 沉稳", VoiceType.M),
        CloudVoice(2, "Ethan", "晨煦 · 阳光", VoiceType.M),
        CloudVoice(3, "Kai", "凯 · 舒缓", VoiceType.M),
        CloudVoice(4, "Moon", "月白 · 率性", VoiceType.M),
        CloudVoice(5, "Ryan", "甜茶 · 生动", VoiceType.M),
        CloudVoice(6, "Cherry", "芊悦 · 自然", VoiceType.F),
        CloudVoice(7, "Serena", "苏瑶 · 温柔", VoiceType.F),
        CloudVoice(8, "Maia", "四月 · 知性", VoiceType.F)
    ));

    fun voice(sid: Int?) = voices.find { it.sid == sid }
    companion object {
        fun from(engine: String?) = entries.find { it.engine == engine?.substringBefore('/') }
    }
}

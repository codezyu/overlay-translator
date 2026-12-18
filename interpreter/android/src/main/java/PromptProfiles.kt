package app.interpreter.bili

import org.json.JSONObject

enum class PromptTask(val title: String, val standard: String, val style: String, val alternate: String) {
    TRANSLATE("翻译", "逐条翻译成自然简洁的简体中文，保留专名", "口语配音",
        "把每条对白译成适合直接朗读的简体中文。优先用短句和日常口语，保留原意、称呼和人物语气。不要附英文原文。"),
    SPLIT("断句", "合并同一句的碎字幕，换人、完整句意、明显停顿时断开。每句不超过45字", "短句优先",
        "按自然呼吸与语义断句，优先在短语边界停顿，每句尽量不超过22字。换人时必须断开。"),
    TONE("语气与节奏", "根据语义判断语气、语速和句后停顿，保持自然连贯", "平稳讲解",
        "以清晰、平稳的讲解为主。仅在明显的疑问或重点处改变语气，语速保持在0.95至1.05，段落之间适当停顿。"),
    POLISH("中文补标点", "仅补标点，禁止增删改原文字符", "轻停顿",
        "按自然口语补标点，减少不必要的逗号。保留全部原文字符，不改写。");

    val presets get() = linkedMapOf("默认" to standard, style to alternate)
}

data class PromptProfile(val selected: String = "默认", val custom: Map<String,String> = emptyMap()) {
    fun choices(task: PromptTask) = task.presets + custom.filterKeys { it !in task.presets }
    fun resolve(task: PromptTask) = choices(task)[selected]?.takeIf { it.isNotBlank() } ?: task.standard
}

fun DubbingOptions.prompt(task: PromptTask) = prompts[task]?.resolve(task) ?: task.standard

fun encodePrompts(profiles: Map<PromptTask,PromptProfile>) = JSONObject().apply {
    profiles.forEach { (task,p) ->
        put(task.name,JSONObject().put("selected",p.selected).put("custom",JSONObject(p.custom)))
    }
}

fun decodePrompts(json: JSONObject?): Map<PromptTask,PromptProfile> {
    val profiles = mutableMapOf<PromptTask,PromptProfile>()
    for (task in PromptTask.values()) {
        val row = json?.optJSONObject(task.name) ?: continue
        val custom = row.optJSONObject("custom") ?: JSONObject()
        val entries = custom.keys().asSequence().filter { it.isNotBlank() && it !in task.presets && custom.optString(it).isNotBlank() }
            .associateWith { custom.getString(it) }
        val selected = row.optString("selected").takeIf { it in entries || it in task.presets } ?: "默认"
        profiles[task] = PromptProfile(selected,entries)
    }
    return profiles
}

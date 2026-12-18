package app.interpreter.bili

import org.json.JSONObject

enum class PromptTask(val title: String, val standard: String, val style: String, val alternate: String) {
    REVIEW("语音识别纠错","识别语音转写中不自然的循环。根据上下文选择忠实完整的候选。若另一份转写能补回被重复覆盖的内容且符合语境，优先选它。真实强调、引用和有意义的重复保留原文。",
        "保守纠错","仅在明显机械重复且语义不通时选择去重版或较完整的第二份识别结果。口吃、强调、诗歌、歌词或有疑问时保留原文。"),
    CAST("说话人分析","根据提问、回应、称呼、上下文和人物背景判断每条字幕的说话人。已有角色再次出现时沿用原编号，有歧义时选择最可能的已有角色，不为凑人数创建角色。",
        "双人访谈","区分主持人和嘉宾。注意追问、反问、引述与简短附和，不要机械交替。同一个人连续说话时保持编号。"),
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

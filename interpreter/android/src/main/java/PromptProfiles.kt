package app.interpreter.bili

import org.json.JSONObject

internal const val SUBTITLE_TRANSLATION = "逐条翻译成自然简洁的简体中文，保留专名"

private const val LISTENING_TRANSLATION = """把英文或其他外语对白译成自然的简体中文。听众不看字幕，只听一遍就要能跟上。保留说话人原来的口吻和人称，像本人用中文在交谈，不要改成第三人称解说。
先读完整段对话，弄清谁在说什么，再按原编号写译文。遇到跨条的半句话，先在心里把整句话说顺，再按时间顺序分配到对应的字幕里。让前后两条连起来读得通，不重复，不把别人的话挪过来。
按中文习惯安排语序。先说清谁做了什么，再交代条件或原因。把多层修饰拆成容易听懂的短句，一句说清一件事。用常用动词，少用抽象名词和书面套话。用逗号留出自然停顿，别把一句话切得太碎。
代词容易听混时，只在上下文明确的情况下补出人名或事物名称。保留追问、反问、犹豫、强调和附和的区别。例如，陈述后的 Right? 可以译为“对吧？”，回答别人的 Right. 可以译为“没错。”
准确保留专名、术语、数字、单位、否定、条件和不确定程度。不概括，不省略观点，不补充原文没有的信息。不附原文或解释。"""

enum class PromptTask(val title: String, val standard: String, val style: String, val alternate: String) {
    REVIEW("语音识别纠错","识别语音转写中不自然的循环。根据上下文选择忠实完整的候选。若另一份转写能补回被重复覆盖的内容且符合语境，优先选它。真实强调、引用和有意义的重复保留原文。",
        "保守纠错","仅在明显机械重复且语义不通时选择去重版或较完整的第二份识别结果。口吃、强调、诗歌、歌词或有疑问时保留原文。"),
    CAST("说话人分析","根据提问、回应、称呼、上下文和人物背景判断每条字幕的说话人。已有角色再次出现时沿用原编号，有歧义时选择最可能的已有角色，不为凑人数创建角色。",
        "双人访谈","区分主持人和嘉宾。注意追问、反问、引述与简短附和，不要机械交替。同一个人连续说话时保持编号。"),
    TRANSLATE("翻译", LISTENING_TRANSLATION, "口语配音",
        "把每条对白译成适合直接朗读的简体中文。优先用短句和日常口语，保留原意、称呼和人物语气。不要附英文原文。"),
    SPLIT("断句", "合并同一句的碎字幕，换人、完整句意、明显停顿时断开。每句不超过45字", "短句优先",
        "按自然呼吸与语义断句，优先在短语边界停顿，每句尽量不超过22字。换人时必须断开。"),
    TONE("语气与节奏", "根据语义判断语气、语速和句后停顿，保持自然连贯", "平稳讲解",
        "以清晰、平稳的讲解为主。仅在明显的疑问或重点处改变语气，语速保持在0.95至1.05，段落之间适当停顿。"),
    POLISH("中文补标点", "仅补标点，禁止增删改原文字符", "轻停顿",
        "按自然口语补标点，减少不必要的逗号。保留全部原文字符，不改写。");

    // Keep the persisted default key stable, including for existing installations.
    fun displayName(key: String) = if (this == TRANSLATE && key == "默认") "听书模式（默认）" else key
    val presets get() = linkedMapOf("默认" to standard, style to alternate).also {
        if (this == TRANSLATE) it["简洁字幕（原版）"] = SUBTITLE_TRANSLATION
    }
    fun cacheBaseline() = if (this == TRANSLATE) SUBTITLE_TRANSLATION else standard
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

package app.interpreter.bili

private val turnBreak = Regex("""(?<=[。！？!?])(?=[^。！？!?」”’])""")
private fun String.question() = endsWith('？') || endsWith('?')

// ASR gives a single time range for rapid exchanges. Keep display and speech
// aligned, and let the cast worker classify each part independently.
fun dialogueTurns(cue: Cue): List<Cue> {
    val duration = cue.end - cue.start
    if (duration < 800) return listOf(cue)
    val parts = cue.text.split(turnBreak)
    if (parts.size < 2) return listOf(cue)
    val speech = cue.spoken.split(turnBreak)
    if (parts.size != speech.size || parts.indices.any { !speakable(parts[it]) || !speakable(speech[it]) ||
            parts[it].trim().question() != speech[it].trim().question() }) return listOf(cue)
    val weights = speech.map { s -> s.count { it.isLetterOrDigit() }.coerceAtLeast(2) }
    val total = weights.sum()
    if (duration < parts.size * 400L) return listOf(cue)
    val remainder = duration - parts.size * 400L
    var start = cue.start
    var used = 0
    return parts.mapIndexed { i, text ->
        used += weights[i]
        val end = cue.start + (i+1)*400L + remainder*used/total
        val reading = if (i == parts.lastIndex) cue.reading.copy(continues=null) else
            Reading(internalBreak=true,tone=if (text.trim().question()) "question" else "neutral", speed=cue.reading.speed,continues=if (i == 0) cue.reading.continues else null)
        Cue(start,end,text,reading,speech[i]).also { start = end }
    }
}

fun jointCastPrompt(cfg: CastConfig, prompt: String): String {
    val roles = castRequest(cfg,emptyList(),emptyMap(),emptyList())
    return """
        同批判断说话人。$prompt $IDENTITY_RULE
        人物设置 $roles
        每个编号的值必须为对象，保留 text、读音和断句字段，追加 cast 数组。每项为 [角色编号,置信度0到100,姓名或身份]，编号从1到${cfg.max}，必须选最可能的角色。
        同一条内不同人的问答要用中文问号和句号分开。无论是否有问号，均按。！？分句，每小句按顺序各一项，例如「你读书吗？我常读。」对应 "cast":[[1,96,"采访者"],[2,96,"受访者"]]。同一个人的多句话也逐句重复编号。
        结合上下文保持身份一致，区分采访和自问自答，勿机械轮换。不得添加对白。
    """.trimIndent()
}

fun jointCastFile(dir: java.io.File, scope: String, cfg: CastConfig, opts: DubbingOptions, lines: List<Cue>): java.io.File {
    val speedMode = if (opts.quickFor(PromptTask.TRANSLATE)) "#quick" else ""
    val key = digestKey("joint-v3|$scope|${opts.model}${opts.routeTag(PromptTask.CAST)}$speedMode|${opts.prompt(PromptTask.CAST)}|" +
        castRequest(cfg,lines,emptyMap(),emptyList()))
    return java.io.File(dir,"joint-$key.json")
}

fun jointRoles(turns: List<Cue>, cast: List<CastHint>, max: Int): org.json.JSONObject? {
    if (cast.size != turns.size || cast.any { (id,score) -> id !in -1 until max || score !in 0..100 }) return null
    val rows = org.json.JSONArray()
    cast.forEachIndexed { i,(id,score,name) ->
        rows.put(org.json.JSONObject().put("i",i).put("role",id+1).put("confidence",score).put("name",name))
    }
    return org.json.JSONObject().put("roles",rows)
}

package app.interpreter.bili

fun chineseRank(code: String): Int? = when (val lang = code.lowercase()) {
    "zh-cn", "zh-hans", "zh" -> 0
    "zh-hant", "zh-tw", "zh-hk" -> 1
    "ai-zh", "ai-zh-cn", "ai-zh-hans" -> 3
    else -> if (lang.startsWith("zh-")) 2 else null
}

data class Alignment(val speed: Float, val offset: Int)

// Map media time to the synthesized file, preserving pitch and avoiding a queue of late lines.
fun align(duration: Int, start: Long, end: Long, now: Long, rate: Double): Alignment? {
    if (duration <= 0 || now !in start until end || rate <= 0) return null
    val factor = (duration.toDouble() / (end-start)).coerceIn(1.0,1.65)
    val offset = ((now-start)*factor).toInt()
    if (offset >= duration) return null
    return Alignment((factor*rate).coerceIn(0.5,2.0).toFloat(),offset)
}

fun isPlayerPage(url: String?): Boolean {
    val page = url?.substringBefore('?')?.substringBefore('#')
    return page == "https://player.bilibili.com/player.html" ||
        page == "https://www.bilibili.com/blackboard/webplayer/mbplayer.html"
}

package app.interpreter.bili

// Split embedded exchanges before any cloud operation. The local script,
// speaker hints and optional punctuation pass must share the same intervals.
fun chineseTurns(track: Track): List<Cue> = track.lines.flatMapIndexed { i,text ->
    dialogueTurns(Cue(track.bounds[2*i],track.bounds[2*i+1],text,spoken=track.spoken(i)))
}

fun List<Cue>.asChineseTrack() = Track("中文配音",LongArray(size*2) { n ->
    if (n%2 == 0) this[n/2].start else this[n/2].end
},map { it.text },map { it.reading },map { it.spoken },embeddedChinese=true)

// Original captions remain available through network failures. Updates replace
// the corresponding minute, never append a second copy of its dialogue.
class ChineseScript(lines: List<Cue>) {
    private val local = lines.groupBy { (it.start / WINDOW_MS).toInt() }
    private val analyzed = mutableMapOf<Int,List<Cue>>()
    private var snapshot: Track? = null
    fun publish(i: Int, cues: List<Cue>) {
        if (cues.isEmpty() && !local[i].isNullOrEmpty()) return
        analyzed[i] = cues
        snapshot = null
    }
    fun view(): Track = snapshot ?: local.flatMap { (i,rows) -> analyzed[i] ?: rows }
        .asChineseTrack().also { snapshot = it }
}

private val interview = Regex("采访|访谈|专访|播客|对谈|podcast|interview",RegexOption.IGNORE_CASE)
private val reply = Regex("^(是的|对的|没错|当然|没有|不是|我|嗯|对[，。！]|是[，。！]|不[，。！])")
private val greeting = Regex("^(欢迎收听|欢迎收看|欢迎来到)")
private val thanks = Regex("很高兴来到|谢谢邀请|感谢邀请")

// Only adjust playback, never feed guesses back to clustering or AI profiles.
fun Track.fillInterviewTurns(title: String, cfg: CastConfig, local: IntArray,
                             hints: List<CastHint?>, ids: IntArray) {
    if (!embeddedChinese || cfg.mode == CastMode.LOCAL || cfg.max < 2 || cfg.min > 2 ||
        ids.any { it > 1 } || !(interview.containsMatchIn(title) ||
            lines.take(12).any { interview.containsMatchIn(it) })) return
    for (i in 1 until lines.size) {
        if (local[i] >= 0 || hints[i] != null) continue
        val a = lines[i-1].trim()
        val b = lines[i].trim()
        val question = a.endsWith("？") || a.endsWith("?")
        val echo = b.length in 2..8 && b.last() in "？?" && a.contains(b.dropLast(1))
        val mirror = a.length >= 4 && b.isNotEmpty() && a.first() in "你我" &&
            b.first() in "你我" && a.first() != b.first() &&
            a.drop(1).trimEnd('。','！','!') == b.drop(1).trimEnd('。','！','!')
        val change = bounds[2*i]-bounds[2*i-1] <= 1800 &&
            (question && reply.containsMatchIn(b) || echo || mirror ||
                greeting.containsMatchIn(b) && lines.subList(maxOf(0,i-2),i).any { thanks.containsMatchIn(it) })
        ids[i] = if (change) 1-ids[i-1] else ids[i-1]
    }
}

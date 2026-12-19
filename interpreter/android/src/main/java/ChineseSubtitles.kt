package app.interpreter.bili

// Split embedded exchanges before any cloud operation. The local script,
// speaker hints and optional punctuation pass must share the same intervals.
fun chineseTurns(track: Track): List<Cue> = track.lines.flatMapIndexed { i,text ->
    dialogueTurns(Cue(track.bounds[2*i],track.bounds[2*i+1],text,spoken=track.spoken(i)))
}

fun List<Cue>.asChineseTrack() = Track("中文配音",LongArray(size*2) { n ->
    if (n%2 == 0) this[n/2].start else this[n/2].end
},map { it.text },map { it.reading },map { it.spoken })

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

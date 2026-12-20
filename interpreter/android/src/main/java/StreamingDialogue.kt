package app.interpreter.bili

/**
 * An audio window is a unit of work for the recognizer. It is not required
 * to be a complete utterance. Only translated dialogue uses these views.
 * The original rows, timestamps and ASR cache remain immutable.
 */
internal data class DialogueWindow(val ready: List<Cue>, val tail: List<Cue>)

internal class StreamingDialogue(private val slot: Long, private val count: Int, private val recognized: Boolean) {
    private val windows = mutableMapOf<Int,DialogueWindow>()
    private fun split(index: Int, original: List<Cue>) = windows.getOrPut(index) {
        splitDialogueWindow(original,(index+1)*slot,index==count-1,recognized)
    }

    // Only immediate neighbours are required, even when entering in the
    // middle of the video. No mutable carry cursor that could be lost on seek.
    fun packet(index: Int, raw: List<Cue>, previous: List<Cue>, marked: (Cue) -> Int? = { null }): DialogueWindow {
        require(index in 0 until count)
        val current = split(index,raw)
        if (index==0) return current
        return current.copy(ready=resumeDialogue(split(index-1,previous).tail,current.ready,recognized,marked))
    }
}

// Time ranges can straddle the old minute mark. Protect logical output
// packets in a combined request, including empty windows and retry subsets.
internal fun packetBoundaries(sizes: List<Int>): Set<Int> {
    val cuts = mutableSetOf<Int>()
    var offset = 0
    for (size in sizes) {
        if (size>0 && offset>0) cuts.add(offset)
        offset += size
    }
    return cuts
}

private val sentenceStop = Regex("""[。！？!?]+[”’」』"]*|[.]+[”’"]*(?=\s)""")
private val clauseStop = Regex("""[,，;；、:：](?!\d)""")
private val abbreviated = Regex("""(?i)(?:\b[a-z]|\b(?:mr|mrs|ms|dr|prof|e\.g|i\.e|vs))\.$""")

// Raw ASR gives us times for an entire utterance, not each word. Split only
// at punctuation, with contiguous subintervals and the original outer ends.
private fun splitClause(cue: Cue, last: Boolean): Pair<Cue,Cue>? {
    val text = cue.text
    val duration = cue.end-cue.start
    if (duration < 900L) return null
    val weight = text.count { it.isLetterOrDigit() }
    if (weight < 2) return null
    fun find(regex: Regex): Int? {
        val ends = regex.findAll(text).map { it.range.last+1 }.filter { n ->
            n < text.length && !abbreviated.containsMatchIn(text.take(n)) &&
                speakable(text.take(n)) && speakable(text.drop(n))
        }
        return if (last) ends.lastOrNull() else ends.firstOrNull()
    }
    val cut = find(sentenceStop) ?: if (duration > 12_000) find(clauseStop) else null
    if (cut == null) return null
    val a = text.take(cut).trimEnd()
    val b = text.drop(cut).trimStart()
    val offset = duration*a.count { it.isLetterOrDigit() }/weight
    val mid = cue.start + offset.coerceIn(400L,duration-400L)
    return Cue(cue.start,mid,a) to Cue(mid,cue.end,b)
}

private fun Cue.hardStop() = text.trimEnd().trimEnd('"','\'','”','’','」','』',')','）').trimEnd()
    .lastOrNull()?.let { it in "？！?!；;" } == true

// The decision to hold a tail cannot depend on how quickly the next ASR job
// finishes. A cold seek and a cached replay must select the same words.
internal fun splitDialogueWindow(rows: List<Cue>, boundary: Long, last: Boolean,
                                 recognition: Boolean): DialogueWindow {
    val stable = DialogueWindow(rows,emptyList())
    val end = rows.lastOrNull() ?: return stable
    if (last || end.hardStop()) return stable
    // A local recognizer routinely inserts a period when its PCM ends even
    // in mid-sentence. Authored captions have stronger punctuation evidence.
    val clipped = recognition && end.end >= boundary-180L
    if (!clipped && (end.end < boundary-1200L || end.endsStatement()))
        return stable
    val split = splitClause(end,last=true)
    if (split != null) {
        val (head,tail) = split
        // A long, unpunctuated ASR run can still contain a final short clause.
        val shorter = if (tail.end-tail.start > 12_000) splitClause(tail,last=true) else null
        if (shorter != null) return DialogueWindow(rows.dropLast(1)+head+shorter.first,listOf(shorter.second))
        return DialogueWindow(rows.dropLast(1)+head,listOf(tail))
    }
    var first = rows.lastIndex
    while (first > 0) {
        val prior = rows[first-1]
        if (end.end-prior.start > 12_000 || prior.hardStop() || parallelBoundary(prior,rows[first])) break
        first--
    }
    return DialogueWindow(rows.take(first),rows.drop(first))
}

private fun connect(left: Cue, right: Cue, recognized: Boolean): Cue {
    val a = left.text.trimEnd()
    val prefix = if (recognized && !abbreviated.containsMatchIn(a)) a.trimEnd('.','。') else a
    val b = right.text.trimStart()
    val space = if (prefix.lastOrNull()?.isLetterOrDigit() == true && b.firstOrNull()?.isLetterOrDigit() == true &&
        (prefix.last().code < 128 || b.first().code < 128)) " " else ""
    return Cue(left.start,right.end,prefix+space+b)
}

// The held source is consumed exactly once, by the following request. Join
// only through the first clause of the next utterance. Keep the next question
// separate, even if ASR packed half a minute of conversation into one row.
internal fun resumeDialogue(tail: List<Cue>, ready: List<Cue>, recognized: Boolean,
                            marked: (Cue) -> Int? = { null }): List<Cue> {
    if (tail.isEmpty()) return ready
    if (ready.isEmpty()) return tail
    val left = tail.last()
    val right = ready.first()
    val first = right.text.trimStart()
    if (right.start-left.end !in 0L..1200L || left.hardStop() || first.startsWith("-") ||
        first.startsWith("—") || marked(left)!=marked(right)) return tail+ready
    val split = splitClause(right,last=false)
    val head = split?.first ?: right
    if (marked(head)!=marked(left)) return tail+ready
    return buildList {
        addAll(tail.dropLast(1))
        add(connect(left,head,recognized))
        if (split != null) add(split.second)
        addAll(ready.drop(1))
    }
}

package app.interpreter.bili

// Session-scoped. Only the player clock, text and completed audio measurements
// enter this planner. It neither opens files nor selects synthesis engines.
class SpeechPlanner {
    private val measured = mutableMapOf<Int,VoiceTiming>()
    private val dialogue = DialogueTiming()

    fun measured(t:Track,start:Int,end:Int,ms:Int) {
        if (ms<=0) measured.remove(start)
        else measured[start] = VoiceTiming(ms,voicePaceMs((start..end).joinToString("") { t.spoken(it) }))
    }

    fun completed(t:Track,end:Int,now:Long) {
        val hint = t.readings.getOrNull(end) ?: Reading()
        val mark = t.lines[end].trimEnd().lastOrNull()
        val pause = when {
            hint.openEnd || hint.join || mark in listOf('，',',','、','：') -> 80
            mark in listOf('？','！','?','!') -> 245
            mark in listOf('。','.','；',';') -> 180
            else -> 110
        }
        dialogue.complete(end,now,if (hint.pause>0) (hint.pause+pause)/2 else pause)
    }

    fun plan(t:Track,q:SpeechQueue,ends:Map<Int,Int>,ready:Set<Int>,speakers:IntArray?,now:Long):Boolean {
        val start = q.next
        if (start !in t.lines.indices) return false
        measured.keys.removeAll { it < start }
        val end = ends[start] ?: start
        val hint = t.readings.getOrNull(end) ?: Reading()
        val batch = mutableListOf<VoiceTiming>()
        var i = start
        while (i in ready && batch.size<8 && t.bounds[i*2]-t.bounds[start*2]<20000) {
            val timing = measured[i] ?: break
            if (i>start && t.bounds[i*2]-t.bounds[i*2-1]>700) break
            val last = ends[i] ?: i
            batch.add(timing.copy(endMs=t.bounds[last*2+1],pause=t.readings.getOrNull(last)?.pause ?: 0))
            i = last+1
        }
        q.prepare(end,hint,batch)
        val same = speakers==null || (speakers.getOrNull(start)?.let { it>=0 && it==speakers.getOrNull(start-1) }==true)
        return dialogue.ready(t.bounds,start,now,same)
    }
}

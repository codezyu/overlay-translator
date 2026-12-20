package app.interpreter.bili

import android.content.Context
import org.json.JSONObject

internal data class SpeakerMark(val start: Long, val end: Long, val id: Int) {
    val key get() = "$start-$end"
    fun overlap(a: Long, b: Long) = (minOf(b,end)-maxOf(a,start)).coerceAtLeast(0L)
}

// Wording changes after translation, the original audio clock does not.
// Never extend a partial correction across another explicitly marked speaker.
internal class SpeakerMarks(marks: List<SpeakerMark>) {
    val entries = marks.sortedBy { it.start }
    // Reuse the index for every line of a role update. Old app versions
    // sometimes saved overlapping intervals, so end times may be unsorted.
    private val latestEnd = LongArray(entries.size).apply {
        for (i in indices) this[i] = maxOf(entries[i].end,if (i==0) 0L else this[i-1])
    }

    fun role(start: Long, end: Long): Int? {
        if (end <= start) return null
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo+hi) ushr 1
            if (latestEnd[mid] <= start) lo = mid+1 else hi = mid
        }
        var answer: Int? = null
        var covered = 0L
        var until = start
        for (i in lo until entries.size) {
            val mark = entries[i]
            if (mark.start >= end) break
            if (mark.end <= start) continue
            if (mark.start == start && mark.end == end) return mark.id
            if (answer != null && answer != mark.id) return null
            answer = mark.id
            covered += mark.overlap(until,end)
            until = maxOf(until,mark.end)
        }
        return answer?.takeIf { covered*5 >= (end-start)*4 }
    }
}

// Store explicit feedback separately from rolling model guesses.
class SpeakerFeedback(context: Context, clip: Clip) {
    private val prefs = context.getSharedPreferences("speaker-feedback-${clip.id}-${clip.cid}",Context.MODE_PRIVATE)
    @Volatile private var cached: SpeakerMarks? = null
    private fun readMarks() = SpeakerMarks(prefs.all.mapNotNull { (key,value) ->
        runCatching {
            val start = key.substringBefore('-').toLong()
            val end = key.substringAfter('-').toLong()
            val role = JSONObject(value as String).getInt("role")
            SpeakerMark(start,end,role).takeIf { start >= 0 && end > start && role >= 0 }
        }.getOrNull()
    })

    fun role(t: Track, i: Int): Int? {
        val marks = cached ?: readMarks().also { cached = it }
        return marks.role(t.bounds[2*i],t.bounds[2*i+1])
    }

    internal fun lookup(): (Cue) -> Int? {
        val marks = readMarks()
        return { cue -> marks.role(cue.start,cue.end) }
    }

    internal fun snapshot(t: Track): (Int) -> Int? {
        val marks = cached ?: readMarks()
        return { i -> marks.role(t.bounds[2*i],t.bounds[2*i+1]) }
    }

    fun set(t: Track, lines: IntRange, id: Int?, label: String) {
        val selected = mergeIntervals(lines.map { longArrayOf(t.bounds[2*it],t.bounds[2*it+1]) })
        if (selected.isEmpty()) return
        val edit = prefs.edit()
        // Keep the parts outside this correction intact, including any gaps
        // between lines. Model workers should see the entire edit at once.
        for (mark in (cached ?: readMarks()).entries) {
            if (selected.none { mark.overlap(it[0],it[1]) > 0 }) continue
            val raw = prefs.getString(mark.key,null) ?: continue
            edit.remove(mark.key)
            for ((start,end) in subtractIntervals(listOf(longArrayOf(mark.start,mark.end)),selected))
                edit.putString("$start-$end",raw)
        }
        if (id != null) {
            val at = System.currentTimeMillis()
            for (i in lines) {
                edit.putString("${t.bounds[2*i]}-${t.bounds[2*i+1]}",JSONObject().put("role",id)
                    .put("text",t.lines[i]).put("label",label).put("at",at).toString())
            }
        }
        edit.apply()
        cached = null
    }

    fun latest() = prefs.all.values.mapNotNull { runCatching { JSONObject(it as String) }.getOrNull() }
        .sortedByDescending { it.optLong("at") }.distinctBy { it.optInt("role") }.associateBy { it.optInt("role") }
}

fun shortProfile(name: String, sample: String?, confirmed: Boolean): String {
    val quote = sample?.trim()?.take(42).orEmpty()
    return if (quote.isBlank()) name else "$name，${if (confirmed) "用户纠正的发言" else "代表发言"}「$quote」"
}


fun correctionChoices(current: Int, known: List<Int>, cfg: CastConfig): List<Int> {
    val pool = (known + current + (0 until cfg.min) + cfg.names.keys).filter { it in 0 until cfg.max }.distinct()
    return (if (pool.size < 2) (0 until cfg.max).toList() else pool).sorted().filter { it != current }
}

package app.interpreter.bili

import android.content.Context
import org.json.JSONObject

// Store explicit feedback separately from rolling model guesses.
class SpeakerFeedback(context: Context, clip: Clip) {
    private val prefs = context.getSharedPreferences("speaker-feedback-${clip.id}-${clip.cid}",Context.MODE_PRIVATE)
    private fun key(t: Track, i: Int) = "${t.bounds[2*i]}-${t.bounds[2*i+1]}"
    fun role(t: Track, i: Int): Int? {
        val raw = prefs.getString(key(t,i),null) ?: return null
        return runCatching {
            val row = JSONObject(raw)
            row.getInt("role").takeIf { row.getString("text") == t.lines[i] }
        }.getOrNull()
    }

    // Built once on the projection worker. Most clips have no manual marks.
    internal fun snapshot(t: Track): (Int) -> Int? {
        val marks = prefs.all
        if (marks.isEmpty()) return { null }
        return { i ->
            (marks[key(t,i)] as? String)?.let { raw ->
                runCatching {
                    val row = JSONObject(raw)
                    row.getInt("role").takeIf { row.getString("text") == t.lines[i] }
                }.getOrNull()
            }
        }
    }

    fun set(t: Track, i: Int, id: Int?, label: String) {
        val key = key(t,i)
        val edit = prefs.edit()
        if (id == null) edit.remove(key)
        else edit.putString(key,JSONObject().put("role",id).put("text",t.lines[i])
            .put("label",label).put("at",System.currentTimeMillis()).toString())
        edit.apply()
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

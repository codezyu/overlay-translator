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

    fun toggle(t: Track, i: Int, id: Int, label: String) {
        val key = key(t,i)
        val edit = prefs.edit()
        if (role(t,i) != null) edit.remove(key)
        else edit.putString(key,JSONObject().put("role",id).put("text",t.lines[i])
            .put("label",label).put("at",System.currentTimeMillis()).toString())
        edit.apply()
    }

    fun latest() = prefs.all.values.mapNotNull { runCatching { JSONObject(it as String) }.getOrNull() }
        .sortedByDescending { it.optLong("at") }.distinctBy { it.optInt("role") }.associateBy { it.optInt("role") }
}

fun shortProfile(name: String, sample: String?, confirmed: Boolean): String {
    val quote = sample?.trim()?.take(42).orEmpty()
    return if (quote.isBlank()) name else "$name，${if (confirmed) "用户确认的发言" else "代表发言"}「$quote」"
}

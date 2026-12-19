package app.interpreter.bili

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class HistoryEntry(
    val input: String,
    val bvid: String,
    val cid: Long,
    val title: String,
    val time: Long,
    val cover: String = "",
)

// 最近解析成功的视频链接，存在应用私有 SharedPreferences 里，覆盖升级后保留。
class VideoHistory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("history", Context.MODE_PRIVATE)

    private fun key(bvid: String, cid: Long) = "resume-$bvid-$cid"
    fun position(bvid: String, cid: Long) = prefs.getLong(key(bvid,cid),0L)
    fun save(clip: Clip, ms: Long) {
        val key = key(clip.id,clip.cid)
        val edit = prefs.edit()
        if (ms > 0) edit.putLong(key,ms) else edit.remove(key)
        edit.apply()
    }

    fun list(): List<HistoryEntry> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val input = item.optString("input")
                val bvid = item.optString("bvid")
                if (input.isBlank() || bvid.isBlank()) return@mapNotNull null
                HistoryEntry(
                    input = input,
                    bvid = bvid,
                    cid = item.optLong("cid"),
                    title = item.optString("title"),
                    time = item.optLong("time"),
                    cover = item.optString("cover"),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun record(input: String, clip: Clip) {
        val link = input.trim()
        if (link.isEmpty()) return
        val entry = HistoryEntry(link, clip.id, clip.cid, clip.title, System.currentTimeMillis(), clip.cover)
        val updated = (listOf(entry) + list().filterNot { it.bvid == clip.id && it.cid == clip.cid }).take(MAX)
        write(updated)
    }

    fun remove(entry: HistoryEntry) {
        prefs.edit().remove(key(entry.bvid,entry.cid)).apply()
        write(list().filterNot { it.bvid == entry.bvid && it.cid == entry.cid })
    }

    private fun write(updated: List<HistoryEntry>) {
        val array = JSONArray()
        for (item in updated) {
            array.put(
                JSONObject()
                    .put("input", item.input)
                    .put("bvid", item.bvid)
                    .put("cid", item.cid)
                    .put("title", item.title)
                    .put("time", item.time)
                    .put("cover", item.cover)
            )
        }
        val keep = updated.map { key(it.bvid,it.cid) }.toSet()
        val edit = prefs.edit().putString(KEY, array.toString())
        prefs.all.keys.filter { it.startsWith("resume-") && it !in keep }.forEach { edit.remove(it) }
        edit.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        private const val KEY = "entries"
        private const val MAX = 30
    }
}

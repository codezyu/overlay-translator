package app.interpreter.bili

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

fun resolutionKey(link: String): String {
    val short = Regex("""https?://b23\.tv/([A-Za-z0-9]+)""").find(link)
    if (short != null) return "short-${short.groupValues[1]}"
    val bv = Regex("""BV[A-Za-z0-9]{10}""").find(link)?.value ?: return digestKey(link)
    val page = Regex("""[?&]p=(\d+)""").find(link)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    return "$bv-$page"
}

fun subtitleSnapshot(source: SubtitleInput?): JSONObject {
    val json = JSONObject().put("available",source != null)
    if (source == null) return json
    val t = source.track
    return json.put("language",t.language).put("key",source.key).put("chinese",source.chinese)
        .put("lines",JSONArray(t.lines)).put("bounds",JSONArray(t.bounds.toList()))
}

fun decodeSnapshot(json: JSONObject): SubtitleInput? {
    if (!json.getBoolean("available")) return null
    val lines = json.getJSONArray("lines")
    val bounds = json.getJSONArray("bounds")
    require(lines.length() > 0 && bounds.length() == lines.length()*2)
    return SubtitleInput(Track(json.getString("language"),LongArray(bounds.length()) { bounds.getLong(it) },
        List(lines.length()) { lines.getString(it) }),json.getBoolean("chinese"),json.getString("key"))
}

class ResolvedVideo(context: Context) {
    private val prefs = context.getSharedPreferences("resolved-videos",Context.MODE_PRIVATE)
    private val root = File(context.filesDir,"resolved-subtitles")
    fun resolve(link: String, refresh: Boolean, current: () -> Boolean): Clip {
        val key = resolutionKey(link)
        if (!refresh) runCatching {
            val v = JSONObject(prefs.getString(key,null) ?: error("miss"))
            Clip(v.getString("id"),v.getLong("cid"),v.getString("title"),v.getLong("duration"),v.getString("cover"))
        }.getOrNull()?.let { return it }
        val clip = Bili.resolve(link)
        if (current()) prefs.edit().putString(key,JSONObject().put("id",clip.id).put("cid",clip.cid)
            .put("title",clip.title).put("duration",clip.durationMs).put("cover",clip.cover).toString()).apply()
        return clip
    }
    private companion object { val tracks = Array(32) { Any() } }
    fun subtitles(clip: Clip, cookie: String?, refresh: Boolean, onCached: () -> Unit = {}, current: () -> Boolean): SubtitleInput? =
        synchronized(tracks[clip.cid.hashCode() and tracks.lastIndex]) {
        if (!current()) throw TaskCancelled()
        val file = AtomicFile(File(root,"${clip.id}-${clip.cid}.json"))
        if (!refresh) runCatching { decodeSnapshot(JSONObject(file.readFully().decodeToString())) }
            .onSuccess { onCached(); return it }
        val source = Bili.subtitles(clip,cookie)
        if (current()) runCatching {
            root.mkdirs()
            val bytes = subtitleSnapshot(source).toString().toByteArray()
            val out = file.startWrite()
            try { out.write(bytes); file.finishWrite(out) }
            catch (e: Exception) { file.failWrite(out); throw e }
        }
        source
    }
}

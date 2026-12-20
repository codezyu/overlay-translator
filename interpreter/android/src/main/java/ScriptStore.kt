package app.interpreter.bili

import android.util.AtomicFile
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal class ScriptStore(private val dir: File) {
    init { dir.mkdirs() }
    // Android AtomicFile requires the caller to exclude a concurrent reader.
    private val fileLock = locks[dir.hashCode() and locks.lastIndex]
    private companion object { val locks = Array(64) { Any() } }
    fun read(key: String, requireReadings: Boolean = false): List<Cue>? = runCatching {
        val json = synchronized(fileLock) { AtomicFile(File(dir,"$key.json")).readFully() }.decodeToString()
        val envelope = JSONObject(json)
        val data = envelope.getString("data")
        check(envelope.getString("hash") == digestKey(data))
        val array = JSONArray(data)
        List(array.length()) { i ->
            val row = array.getJSONArray(i)
            if (requireReadings && row.length() < 8 && row.getString(2).any { it in 'a'..'z' || it in 'A'..'Z' })
                return@runCatching null
            Cue(row.getLong(0),row.getLong(1),row.getString(2),
                Reading(row.optBoolean(3,false), row.optString(4,"neutral"),
                    row.optDouble(5,1.0),row.optInt(6,0),row.optBoolean(8,false),row.opt(9) as? Boolean),row.optString(7,row.getString(2))).also {
                require(it.start >= 0 && it.end > it.start && it.text.isNotBlank())
            }
        }
    }.getOrNull()

    fun save(key: String, lines: List<Cue>): List<Cue> {
        val rows = JSONArray()
        lines.forEach {
            val r = it.reading
            rows.put(JSONArray().put(it.start).put(it.end).put(it.text)
                .put(r.join).put(r.tone).put(r.speed).put(r.pause).put(it.spoken).put(r.openEnd).put(r.continues ?: JSONObject.NULL))
        }
        val data = rows.toString()
        val bytes = JSONObject().put("hash",digestKey(data)).put("data",data).toString().toByteArray()
        val file = AtomicFile(File(dir,"$key.json"))
        synchronized(fileLock) {
            val out = file.startWrite()
            try { out.write(bytes); file.finishWrite(out) }
            catch (e: Throwable) { file.failWrite(out); throw e }
        }
        return lines
    }
}

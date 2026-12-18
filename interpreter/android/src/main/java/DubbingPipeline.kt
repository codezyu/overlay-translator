package app.interpreter.bili

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

const val WINDOW_MS = 60000L

fun digestKey(value: String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

// A seek changes priority, never the set of published minutes.
fun nextMinute(done: BooleanArray, position: Long): Int {
    val target = (position.coerceAtLeast(0) / WINDOW_MS).toInt().coerceAtMost(done.lastIndex)
    for (i in target..minOf(target + 1, done.lastIndex)) if (!done[i]) return i
    return done.indexOfFirst { !it }
}

class ScriptTimeline(val duration: Long) {
    val count = ((duration + WINDOW_MS - 1) / WINDOW_MS).toInt()
    private val minutes = mutableMapOf<Int,List<Cue>>()
    private var anchor = -1
    private var limit = -1
    private var snapshot: Track? = null
    val complete get() = minutes.size == count
    fun publish(i: Int, lines: List<Cue>) {
        require(i in 0 until count && i !in minutes)
        minutes[i] = lines
    }
    fun ready(ms: Long) = minute(ms) in minutes
    private fun minute(ms: Long) = (ms.coerceAtLeast(0) / WINDOW_MS).toInt().coerceAtMost(count-1)
    fun view(ms: Long): Track? {
        val i = minute(ms)
        if (i !in minutes) return null
        if (i < anchor || i > limit || anchor < 0) {
            anchor = i
            limit = i
            snapshot = null
        }
        val before = limit
        while (limit in minutes) limit++
        if (before != limit || snapshot == null) {
            val cues = (anchor until limit).flatMap { minutes.getValue(it) }
            snapshot = Track("中文配音", LongArray(cues.size * 2) { n ->
                if (n % 2 == 0) cues[n/2].start else cues[n/2].end
            }, cues.map { it.text })
        }
        return snapshot
    }
}

private class ScriptStore(private val dir: File) {
    init { dir.mkdirs() }
    fun read(key: String): List<Cue>? = runCatching {
        val json = AtomicFile(File(dir,"$key.json")).readFully().decodeToString()
        val envelope = JSONObject(json)
        val data = envelope.getString("data")
        check(envelope.getString("hash") == digestKey(data))
        val array = JSONArray(data)
        List(array.length()) { i ->
            val row = array.getJSONArray(i)
            Cue(row.getLong(0),row.getLong(1),row.getString(2)).also {
                require(it.start >= 0 && it.end > it.start && it.text.isNotBlank())
            }
        }
    }.getOrNull()

    fun save(key: String, lines: List<Cue>): List<Cue> {
        val rows = JSONArray()
        lines.forEach { rows.put(JSONArray().put(it.start).put(it.end).put(it.text)) }
        val data = rows.toString()
        val bytes = JSONObject().put("hash",digestKey(data)).put("data",data).toString().toByteArray()
        val file = AtomicFile(File(dir,"$key.json"))
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (e: Throwable) { file.failWrite(out); throw e }
        return lines
    }
}

class DubbingPipeline(
    private val context: Context, private val clip: Clip, private val cookie: String?,
    private val options: DubbingOptions, private val cancelled: () -> Boolean,
    private val position: () -> Long, private val status: (String) -> Unit,
    private val publish: (Int,List<Cue>) -> Unit
) {
    fun run(source: SubtitleInput?, duration: Long) {
        val api = DubbingApi(options,cancelled)
        val audio = AudioSource(context,"asr-audio")
        val original = source?.track?.let { t ->
            t.lines.mapIndexed { i, line -> Cue(t.bounds[i*2],t.bounds[i*2+1],line) }
        }
        val byMinute = original?.groupBy { (it.start / WINDOW_MS).toInt() }
        val identity = if (source == null) "asr-v1-${options.recognition}" else
            source.key + digestKey(JSONArray(original!!.map { listOf(it.start,it.end,it.text) }).toString())
        val base = File(context.filesDir,"dubbing/${clip.id}-${clip.cid}/" + digestKey("$duration:$identity"))
        val raw = ScriptStore(File(base,"source"))
        val fingerprint = listOf("v1",options.service,options.model,options.endpoint,options.polish)
        val script = ScriptStore(File(base,digestKey(JSONArray(fingerprint.map { it.toString() }).toString())))
        val done = BooleanArray(((duration + WINDOW_MS - 1) / WINDOW_MS).toInt())
        var finished = 0
        fun accept(i: Int, lines: List<Cue>) {
            done[i] = true
            finished++
            publish(i,lines)
            status("已分析 $finished / ${done.size} 段 · 每段约 1 分钟")
        }
        val file by lazy {
            audio.cleanup(clip.cid)
            audio.prepare(clip,cookie,{ message, percent -> status(message + (percent?.let { " $it%" } ?: "")) },cancelled)
        }
        var input: SpeechInput? = null
        try {
            for (i in done.indices) {
                if (cancelled()) throw TaskCancelled()
                script.read("m$i")?.let { accept(i,it) }
            }
            while (finished < done.size) {
                if (cancelled()) throw TaskCancelled()
                val i = nextMinute(done, position())
                val start = i * WINDOW_MS
                val end = minOf(start + WINDOW_MS,duration)
                val lines = raw.read("m$i") ?: run {
                    val cues = if (byMinute != null) byMinute[i].orEmpty() else {
                        if (input == null) input = SpeechInput(context,options.recognition,api)
                        val pcm = audio.decode(file,start,end,cancelled)
                        status("识别人声 · 第 ${i+1} / ${done.size} 段")
                        input!!.scan(pcm,cancelled) { a,b,recognize ->
                            val key = "u$a-$b"
                            raw.read(key)?.singleOrNull()?.text ?: recognize().also {
                                if (it.isNotBlank()) raw.save(key,listOf(Cue(a,b,it)))
                            }
                        }
                    }
                    raw.save("m$i",cues)
                }
                if (cancelled()) throw TaskCancelled()
                status("处理字幕 · 第 ${i+1} / ${done.size} 段")
                val chinese = source?.chinese ?: (options.service == TextService.OFF)
                val translated = lines.chunked(24).flatMapIndexed { batch, group ->
                    val key = "b$i-$batch"
                    script.read(key) ?: run {
                        val texts = api.render(group.map { it.text },chinese)
                        script.save(key,group.mapIndexed { n, cue -> cue.copy(text = texts[n]) })
                    }
                }
                accept(i,script.save("m$i",translated))
            }
            status("配音脚本已保存 · ${done.size} 段")
        } finally { input?.close() }
    }
}

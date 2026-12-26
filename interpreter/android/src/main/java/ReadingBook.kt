package app.interpreter.bili

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

// Repair missing names in batches, off the playback and translation threads.
class ReadingBook(context: Context) {
    private val prefs = context.getSharedPreferences("english-readings",Context.MODE_PRIVATE)
    private val pending = linkedMapOf<String,String>()
    private var busy = false
    private val tried = mutableSetOf<String>()

    fun render(text: String, pack: String): String = when (pack) {
        "matcha-zh-baker","fanchen-wnj","vits-zh-ll","vits-aishell3" -> readEnglish(text) { prefs.getString(it,null) }
        "melo-zh-en" -> MeloLexicon.text(text)
        else -> if (bilingualPack(pack)) bilingualText(text) else mixedReading(text) { prefs.getString(it,null) }
    }

    @Synchronized fun offer(lines: List<Cue>, api: DubbingApi, model: String, cancelled: () -> Boolean) {
        for (line in lines) for (term in englishPhrases(medicalReading(line.spoken))) {
            val key = term.normalizedTerm()
            if (key.length in 1..80 && !prefs.contains(key) && tried.add(key)) pending[key] = term
        }
        if (busy || pending.isEmpty()) return
        busy = true
        worker.execute {
            Thread.sleep(350)
            while (true) {
                val batch = synchronized(this) {
                    if (cancelled() || pending.isEmpty()) { busy = false; return@execute }
                    pending.keys.take(40).map { pending.remove(it)!! }
                }
                runCatching {
                    val input = JSONObject().put("cues",JSONArray(batch)).toString()
                    val result = api.analyze(model,"为英文词组提供适合中文朗读的通用译名、音译或缩写字母读法。输出从0开始的编号到汉字字符串的对象，不要解释，例如 {\"0\":\"旧金山\"}。",input)
                    val edit = prefs.edit()
                    batch.forEachIndexed { i,s ->
                        val v = result.optString(i.toString()).trim()
                        if (v.length in 1..80 && v.all { it in '一'..'鿿' || it == ' ' } && v != "未知")
                            edit.putString(s.normalizedTerm(),v)
                    }
                    edit.apply()
                }
            }
        }
    }
    companion object { private val worker = Executors.newSingleThreadExecutor() }
}

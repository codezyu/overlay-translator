package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class ReviewMode(val label: String) {
    AUTO("跟随 Go 翻译 · 只复核可疑重复"), GO("OpenCode Go · 只复核可疑重复"), OFF("关闭")
}

// Match words in Latin scripts and individual Han characters. Compare normalized
// tokens but retain the exact spelling and punctuation outside a repeated run.
private val units = Regex("""[㐀-鿿]|[A-Za-z0-9À-ɏ]+(?:['’][A-Za-z]+)*|[ぁ-ヿ가-힣]""")
fun collapseLoops(text: String, includePairs: Boolean = true): String {
    val matches = units.findAll(text).toList()
    val tokens = matches.map { it.value.lowercase(Locale.ROOT) }
    val out = StringBuilder()
    var offset = 0
    var i = 0
    while (i < tokens.size) {
        var longest = 0
        var width = 0
        for (k in 1..minOf(32,(tokens.size-i)/2)) {
            var n = k
            while (i+n < tokens.size && tokens[i+n] == tokens[i+n%k]) n++
            val repeats = n/k
            if (repeats < 2) continue
            val minimum = when {
                includePairs && k >= 3 && (k >= 8 || tokens.subList(i,i+k).sumOf { it.length } >= 12) -> 2
                k == 1 -> 5
                k == 2 && tokens[i].length == 1 && tokens[i+1].length == 1 -> 4
                else -> 3
            }
            if (repeats >= minimum && repeats*k > longest) {
                longest = repeats*k
                width = k
            }
        }
        if (longest == 0) { i++; continue }
        out.append(text,offset,matches[i+width-1].range.last+1)
        offset = matches[i+longest-1].range.last+1
        i += longest
    }
    return if (offset == 0) text else out.append(text.substring(offset)).toString()
}

data class ReviewItem(val index: Int, val original: String, val clean: String, val alternate: String?) {
    fun choice(key: String): String = when (key) {
        "original" -> original
        "clean" -> clean
        "alternate" -> requireNotNull(alternate)
        else -> error("无效的复核选择")
    }
}

fun suspectedLoops(lines: List<Cue>): List<ReviewItem> = lines.mapIndexedNotNull { i,c ->
    val reduced = collapseLoops(c.text)
    if (reduced == c.text) null else ReviewItem(i,c.text,reduced,null)
}

fun reviewInput(lines: List<Cue>, items: List<ReviewItem>): String {
    val cues = JSONArray()
    for (item in items) {
        val i = item.index
        cues.put(JSONObject().put("i",i).put("original",item.original).put("clean",item.clean)
            .put("alternate",item.alternate)
            .put("before",JSONArray(lines.subList(maxOf(0,i-2),i).map { it.text }))
            .put("after",JSONArray(lines.subList(i+1,minOf(lines.size,i+3)).map { it.text })))
    }
    return JSONObject().put("cues",cues).toString()
}

fun applyReview(lines: List<Cue>, items: List<ReviewItem>, answer: JSONObject?): List<Cue> {
    if (answer != null) require(answer.length() == items.size)
    val output = lines.toMutableList()
    for (item in items) {
        val selected = if (answer == null) item.alternate ?: collapseLoops(item.original,false)
            else item.choice(answer.getString(item.index.toString()))
        output[item.index] = lines[item.index].copy(text=selected,spoken=selected)
    }
    return output
}

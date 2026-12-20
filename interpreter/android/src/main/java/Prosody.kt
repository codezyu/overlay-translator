package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject

data class Reading(val join: Boolean = false, val tone: String = "neutral",
                   val speed: Double = 1.0, val pause: Int = 0, val openEnd: Boolean = false, val continues: Boolean? = null,
                   val internalBreak: Boolean = false)

fun Track.sentenceEnd(start: Int, speakers: IntArray?): Int {
    var last = start
    var size = lines.getOrNull(start)?.length ?: return start
    while (last < lines.lastIndex) {
        val reading = readings.getOrNull(last) ?: break
        val next = readings.getOrNull(last+1)
        val gap = bounds[2*last+2] - bounds[2*last+1]
        val backchannel = gap in 0L..450L && reading.pause <= 350 &&
            (speakers != null || reading.join || next?.continues == true) &&
            (interjection(lines[last]) != null || interjection(lines[last+1]) != null &&
                lines[last].trimEnd().lastOrNull() !in listOf('？','！','?','!'))
        val sameTurn = reading.internalBreak || backchannel || (speakers != null && gap in 0L..350L &&
            reading.pause == 0 && reading.tone == "neutral" && next?.tone == "neutral" &&
            lines[last].trimEnd().lastOrNull() in listOf('。','！','？','!','?') &&
            (size <= 12 || lines[last+1].length <= 12))
        if (!sameTurn && (next?.continues == false || (!reading.join && !reading.openEnd && next?.continues != true))) break
        if ((!sameTurn && lines[last].trimEnd().lastOrNull()?.let { it in stops } == true) ||
            gap !in 0L..1200L ||
            bounds[2*last+3] - bounds[2*start] > 8000 || size + lines[last+1].length > 45 ||
            lines[last+1].startsWith("-") || lines[last+1].startsWith("—")) break
        size += lines[last+1].length
        if (speakers != null) {
            val id = speakers.getOrNull(last) ?: break
            if (id < 0 || speakers.getOrNull(last+1) != id) break
        }
        last++
    }
    return last
}

private val stops = "。！？!?；;…."
private val marks = "。！？；，、：…"
private val tones = setOf("neutral","question","excited","serious","gentle","emphasis")

// A model supplies boundaries only. It cannot replace dialogue, timestamps or cue order.
fun sentencePlan(lines: List<Cue>, ends: JSONArray? = null, allowOpen: Boolean = false): List<Cue> {
    val boundaries = mutableMapOf<Int,String>()
    if (ends != null) {
        var previous = -1
        for (n in 0 until ends.length()) {
            val entry = ends.getJSONObject(n)
            val i = entry.getInt("end")
            require(i > previous && i in lines.indices)
            val mark = entry.optString("punct","")
            require(mark.isEmpty() || (mark.length == 1 && mark[0] in marks))
            boundaries[i] = mark
            previous = i
        }
        require(allowOpen || previous == lines.lastIndex)
    }
    var first = 0
    var length = 0
    return lines.mapIndexed { i, cue ->
        length += cue.text.length
        val next = lines.getOrNull(i+1)
        val join = next != null && i !in boundaries && cue.text.lastOrNull()?.let { it in stops } != true &&
            next.start - cue.end in 0L..1200L && next.end - lines[first].start <= 8000 &&
            length + next.text.length <= 45 && !next.text.startsWith("-") && !next.text.startsWith("—") &&
            (ends != null || next.start - cue.end <= 450)
        if (!join) { first = i+1; length = 0 }
        val mark = if (cue.text.last() in stops + marks) "" else boundaries[i].orEmpty()
        cue.copy(text = cue.text + mark, spoken = cue.spoken + mark, reading = Reading(join,openEnd=allowOpen && next == null && i !in boundaries && cue.text.last() !in stops))
    }
}

internal fun toneHint(v: JSONObject): Reading {
    val tone = v.getString("tone")
    require(tone in tones)
    val speed = v.getDouble("speed")
    require(speed.isFinite() && speed > 0)
    return Reading(tone=tone,speed=speed.coerceIn(0.85,1.15),pause=v.getInt("pauseMs").coerceIn(0,600))
}

fun applyTones(lines: List<Cue>, values: JSONObject, known: Map<Int,Reading> = emptyMap()): List<Cue> {
    var start = 0
    val output = lines.toMutableList()
    for (i in lines.indices) {
        if (lines[i].reading.join) continue
        val hint = known[i] ?: toneHint(values.getJSONObject(i.toString()))
        for (k in start..i) {
            val r = lines[k].reading
            output[k] = lines[k].copy(reading = r.copy(tone=hint.tone,speed=hint.speed,
                pause=if (k==i) hint.pause else 0))
        }
        start = i+1
    }
    require(start == lines.size)
    return output
}

fun analysisInput(lines: List<Cue>, before: List<String>, after: List<String>, includeEnds: Boolean = true): String {
    val cues = JSONArray()
    lines.forEachIndexed { i, cue ->
        cues.put(JSONObject().put("id",i).put("text",cue.text).apply {
            if (includeEnds) put("end",!cue.reading.join)
            else if (cue.text.lastOrNull()?.let { it in "。！？!?；;" } == true) put("mustEnd",true)
        }
            .put("gapMs",lines.getOrNull(i+1)?.let { it.start-cue.end } ?: 0))
    }
    return JSONObject().put("before",JSONArray(before.takeLast(4))).put("cues",cues)
        .put("after",JSONArray(after.take(4))).toString()
}

fun parseObject(raw: String): JSONObject =
    JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())

fun speakable(text: String): Boolean = text.codePoints().anyMatch { Character.isLetterOrDigit(it) }

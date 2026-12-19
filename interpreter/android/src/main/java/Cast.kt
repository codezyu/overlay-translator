package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject

enum class CastMode(val title: String) { LOCAL("本地声纹"), GO("仅 AI 语义"), BOTH("声纹 + AI 联合") }
enum class VoiceType(val title: String) { M("男声"), F("女声") }

data class CastConfig(
    val mode: CastMode = CastMode.LOCAL, val min: Int = 1, val max: Int = SPEAKER_MAX_COUNT,
    val types: String = "", val background: String = "", val model: String = "",
    val names: Map<Int,String> = emptyMap()
) {
    init {
        require(min in 1..max && max <= SPEAKER_MAX_COUNT)
        require(types.isEmpty() || min == max && max == types.length && types.all { it in "MF" })
    }
    val summary get() = when {
        types.isNotEmpty() -> "${types.count { it == 'M' }} 男 ${types.count { it == 'F' }} 女"
        min == 1 && max == SPEAKER_MAX_COUNT -> "自动人数"
        min == max -> "$max 人"
        else -> "$min～$max 人"
    }
    fun type(id: Int) = types.getOrNull(id)?.let { VoiceType.valueOf(it.toString()) }
    fun encode(): String = JSONObject().put("mode",mode.name).put("min",min).put("max",max)
        .put("types",types).put("context",background).put("model",model)
        .put("names",JSONObject(names.mapKeys { it.key.toString() })).toString()
    companion object {
        fun decode(value: String?) = runCatching {
            val o = JSONObject(requireNotNull(value))
            val names = o.optJSONObject("names") ?: JSONObject()
            CastConfig(CastMode.valueOf(o.getString("mode")),o.getInt("min"),o.getInt("max"),
                o.optString("types"),o.optString("context"),o.optString("model"),
                names.keys().asSequence().associate { it.toInt() to names.getString(it) })
        }.getOrDefault(CastConfig())
    }
}

fun VoicePack.voiceType() = personalType ?: when (id) {
    "fanchen-wnj","vits-zh-ll" -> VoiceType.M
    "matcha-zh-baker","melo-zh-en" -> VoiceType.F
    else -> null
}

fun castVoices(ids: List<Int>, packs: List<VoicePack>, preferred: RoleVoice?,
               manual: Map<Int,RoleVoice>, config: CastConfig, detected: Map<Int,VoiceType> = emptyMap()): Map<Int,RoleVoice> {
    if (config.types.isEmpty() && detected.isEmpty()) return allocateRoles(ids,packs,preferred,manual)
    val result = manual.filter { (i,v) -> i in ids && packs.any(v::validFor) }.toMutableMap()
    for (i in ids.sorted()) {
        if (i in result) continue
        val type = config.type(i) ?: detected[i] ?: continue
        val matches = matchingVoices(packs,preferred,type)
        result[i] = matches.minByOrNull { v -> result.values.count { it == v } } ?: continue
    }
    val unknown = ids.filter { config.type(it) == null && it !in detected }
    return if (unknown.isEmpty()) result else allocateRoles(unknown + result.keys,packs,preferred,result)
}

data class CastHint(val id: Int, val confidence: Int, val name: String)
data class CueTime(val start: Long, val end: Long)
fun Cue.timeKey() = CueTime(start,end)

fun readHints(json: JSONObject, cues: List<Cue>, max: Int): Map<CueTime,CastHint> {
    val rows = json.getJSONArray("roles")
    require(rows.length() == cues.size)
    return cues.mapIndexed { i, cue ->
        val row = rows.getJSONObject(i)
        require(row.getInt("i") == i)
        val id = row.getInt("role")
        val score = row.getInt("confidence")
        require(id in 0..max && score in 0..100)
        cue.timeKey() to CastHint(id-1,score,row.optString("name").trim().take(16))
    }.toMap()
}

// Voice clusters need not be numbered in the same order as the user's cast.
// Anchor a cluster only when the labelled lines have a clear majority.
fun resolveCast(cfg: CastConfig, local: IntArray, hints: List<CastHint?>): IntArray {
    require(local.size == hints.size)
    if (cfg.max == 1) return IntArray(local.size)
    if (cfg.mode == CastMode.LOCAL) return local.copyOf()
    val strong = hints.map { it?.takeIf { h -> h.id in 0 until cfg.max && h.confidence >= 80 }?.id }
    val counts = strong.filterNotNull().groupingBy { it }.eachCount()
    val anchors = mutableMapOf<Int,Int>()
    val votes = local.indices.filter { local[it] >= 0 && strong[it] != null }
        .groupBy { local[it] }.mapValues { (_,idx) -> idx.mapNotNull { strong[it] }.groupingBy { it }.eachCount() }
    for ((voice, tally) in votes.entries.sortedByDescending { it.value.values.maxOrNull() ?: 0 }) {
        val top = tally.maxByOrNull { it.value } ?: continue
        if (top.value * 2 > tally.values.sum() && top.key !in anchors.values &&
            (top.value >= 2 || top.key == voice || cfg.min == cfg.max)) anchors[voice] = top.key
    }
    val free = (0 until cfg.max).filter { it !in anchors.values }.toMutableSet()
    for (id in local.filter { it >= 0 }.distinct().sorted()) {
        if (id !in anchors) {
            val slot = if (id in free) id else free.firstOrNull() ?: continue
            anchors[id] = slot
            free.remove(slot)
        }
    }
    return IntArray(local.size) { i ->
        val voice = anchors[local[i]] ?: -1
        val ai = strong[i]
        when {
            ai == null -> voice
            ai == voice -> voice
            (counts[ai] ?: 0) >= 2 && (voice < 0 || hints[i]!!.confidence >= 90) -> ai
            ai < cfg.min && hints[i]!!.confidence >= 90 -> ai
            else -> voice
        }
    }
}

fun castRequest(cfg: CastConfig, cues: List<Cue>, roster: Map<Int,String>, before: List<String>): String {
    val input = JSONArray()
    cues.forEachIndexed { i,c -> input.put(JSONObject().put("i",i).put("text",c.text).put("start",c.start).put("end",c.end)) }
    val slots = JSONArray()
    for (i in 0 until cfg.max) slots.put(JSONObject().put("role",i+1).put("name",cfg.names[i] ?: roster[i].orEmpty())
        .put("voice",cfg.type(i)?.title ?: "不限"))
    return JSONObject().put("min",cfg.min).put("max",cfg.max).put("background",cfg.background)
        .put("roles",slots).put("before",JSONArray(before)).put("cues",input).toString()
}

fun alignIdentities(hints: Map<CueTime,CastHint>, known: Map<Int,String>): Map<CueTime,CastHint> {
    val assignments = mutableMapOf<Int,Int>()
    val labels = known.entries.filter { it.value.isNotBlank() }.groupBy { it.value.trim() }
    for (h in hints.values) {
        if (h.id < 0 || h.confidence < 80) continue
        val slot = labels[h.name]?.singleOrNull()?.key ?: continue
        if (slot !in assignments.values) assignments.putIfAbsent(h.id,slot)
    }
    // Complete a swap if a model reordered the roster and labelled only one person.
    for (slot in assignments.values.toList()) {
        if (slot in assignments) continue
        var id = slot
        while (id in assignments.values) id = assignments.entries.first { it.value == id }.key
        assignments[slot] = id
    }
    return hints.mapValues { (_,h) -> h.copy(id=assignments[h.id] ?: h.id) }
}

// Keep tentative playback assignments out of the acoustic clustering model.
fun playbackRoles(cfg: CastConfig, local: IntArray, hints: List<CastHint?>): IntArray {
    val ids = resolveCast(cfg,local,hints)
    var previous = ids.firstOrNull { it >= 0 } ?: 0
    for (i in ids.indices) {
        val guess = hints[i]?.id?.takeIf { it in 0 until cfg.max }
        if (ids[i] < 0) ids[i] = guess ?: previous
        previous = ids[i]
    }
    return ids
}

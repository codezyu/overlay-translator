package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject

// A sid has meaning only within its own model.
data class RoleVoice(val packId: String, val sid: Int) {
    fun validFor(pack: VoicePack): Boolean = pack.id == packId && sid in 0 until pack.speakers &&
        (pack.voices.isEmpty() || pack.voices.any { it.sid == sid })

    fun label(): String {
        val pack = VoicePackCatalog.byId(packId) ?: return "音色包不可用"
        val name = pack.voices.find { it.sid == sid }?.name
        return when {
            name != null -> "${pack.title} · $name"
            pack.speakers > 1 -> "${pack.title.substringAfter(" · ")} · 音色 ${sid+1}"
            else -> pack.title
        }
    }
}

fun allocateRoles(ids: List<Int>, packs: List<VoicePack>, preferred: RoleVoice?,
                  manual: Map<Int,RoleVoice>): Map<Int,RoleVoice> {
    val choices = linkedSetOf<RoleVoice>()
    val primary = packs.find { it.id == preferred?.packId }
    fun add(pack: VoicePack) {
        if (pack.voices.isEmpty()) {
            for (sid in 0 until pack.speakers) choices.add(RoleVoice(pack.id,sid))
        } else {
            pack.voices.filter { it.language == "zh" }.forEach { choices.add(RoleVoice(pack.id,it.sid)) }
        }
    }
    if (primary != null) {
        if (preferred != null && preferred.validFor(primary)) choices.add(preferred)
        add(primary)
    }
    // Let different single-voice models participate before filling from a large library.
    for (pack in packs) choices.add(RoleVoice(pack.id,pack.defaultSid()))
    packs.forEach(::add)
    val result = manual.filter { (id,voice) -> id in ids && packs.any(voice::validFor) }.toMutableMap()
    choices.removeAll(result.values.toSet())
    val available = choices.iterator()
    for (id in ids.sorted()) {
        if (id !in result && available.hasNext()) result[id] = available.next()
    }
    return result
}

// Session speaker numbers can change after seeking. Restore from matching speech
// intervals in the same BVID/cid, without saving raw audio or voice embeddings.
class RoleMemory {
    private data class Saved(val voice: RoleVoice, val ranges: List<Pair<Long,Long>>)
    private val entries = mutableListOf<Saved>()
    private val bindings = mutableMapOf<Int,Saved>()

    internal fun snapshot() = RoleMemory().also {
        it.entries.addAll(entries)
        it.bindings.putAll(bindings)
    }

    fun manual() = bindings.mapValues { it.value.voice }

    fun choose(id: Int, voice: RoleVoice?, turns: List<Turn>) {
        bindings.remove(id)?.let { entries.remove(it) }
        if (voice == null) return
        val ranges = turns.filter { it.speakerId == id && it.endMs > it.startMs }
            .sortedByDescending { it.endMs-it.startMs }.take(24).map { it.startMs to it.endMs }
        val entry = Saved(voice,ranges)
        bindings[id] = entry
        entries.add(entry)
    }

    fun restore(turns: List<Turn>) {
        for (entry in entries) {
            if (entry in bindings.values) continue
            val votes = mutableMapOf<Int,Long>()
            for ((a,b) in entry.ranges) for (turn in turns) {
                if (turn.speakerId < 0) continue
                val overlap = minOf(turn.endMs,b)-maxOf(turn.startMs,a)
                if (overlap > (b-a)/2) votes[turn.speakerId] = (votes[turn.speakerId] ?: 0L) + overlap
            }
            val best = votes.maxByOrNull { it.value } ?: continue
            if (best.value > votes.values.sum()/2 && best.key !in bindings) bindings[best.key] = entry
        }
    }

    fun encode(): String {
        val array = JSONArray()
        for (entry in entries) {
            val times = JSONArray()
            entry.ranges.forEach { times.put(JSONArray().put(it.first).put(it.second)) }
            array.put(JSONObject().put("pack",entry.voice.packId).put("sid",entry.voice.sid).put("times",times))
        }
        return array.toString()
    }

    companion object {
        fun decode(json: String): RoleMemory = runCatching {
            val memory = RoleMemory()
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val voice = RoleVoice(obj.getString("pack"),obj.getInt("sid"))
                val times = obj.getJSONArray("times")
                val ranges = List(times.length()) { n ->
                    val pair = times.getJSONArray(n)
                    pair.getLong(0) to pair.getLong(1)
                }
                if (ranges.isNotEmpty()) memory.entries.add(Saved(voice,ranges))
            }
            memory
        }.getOrElse { RoleMemory() }
    }
}

// Selecting a cloud default authorizes automatic casting only in that account.
// Additional paid services participate only through an explicit role assignment.
fun mixedCastVoices(
    ids: List<Int>, packs: List<VoicePack>, preferred: RoleVoice?,
    manual: Map<Int,RoleVoice>, config: CastConfig, directory: ServiceDirectory,
    detected: Map<Int,VoiceType> = emptyMap()
): Map<Int,RoleVoice> {
    // A personal default enables matching other favorites, never unselected extractions.
    val personalDefault = preferred?.packId?.startsWith("personal-") == true
    val reserved = manual.filterKeys { it in ids }.values.mapTo(hashSetOf()) { it.packId }
    val pool = packs.filter { it.kind != VoicePackKind.ZONOS || it.id !in reserved &&
        (it.id == preferred?.packId || personalDefault && it.personalType != null) }
    val pinned = manual.filter { (id,v) -> id in ids && (directory.accepts(v) ||
        packs.any { it.kind == VoicePackKind.ZONOS && v.validFor(it) }) }
    val cloud = preferred?.let { directory.cloud(it.packId) }
    if (cloud == null) {
        return castVoices(ids.filterNot { it in pinned },pool,preferred,manual,config,detected) + pinned
    }
    val result = manual.filter { (id,v) -> id in ids && packs.any(v::validFor) }.toMutableMap()
    result.putAll(pinned)
    val choices = requireNotNull(cloud.kind.tts).voices.sortedByDescending { it.sid == preferred.sid }
    for (id in ids.sorted()) {
        if (id in result) continue
        val gender = config.type(id) ?: detected[id]
        val best = choices.filter { gender == null || it.gender == gender }
            .minByOrNull { voice -> result.values.count { it == cloud.role(voice) } } ?: continue
        result[id] = cloud.role(best)
    }
    return result
}

fun ServiceDirectory.accepts(v: RoleVoice) =
    cloud(v.packId)?.kind?.tts?.voice(v.sid) != null

fun RoleVoice.cloudLabel(directory: ServiceDirectory): String? {
    val service = directory.cloud(packId) ?: return null
    val voice = service.kind.tts?.voice(sid) ?: return null
    return service.name + " · " + voice.name
}

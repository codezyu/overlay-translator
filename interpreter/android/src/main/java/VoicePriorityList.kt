package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject

internal class VoicePriorityList(val order: Map<VoiceType,List<RoleVoice>> = emptyMap()) {
    fun encode() = JSONObject().apply {
        order.forEach { (type,voices) ->
            put(type.name,JSONArray().apply {
                voices.distinct().forEach { put(JSONArray().put(it.packId).put(it.sid)) }
            })
        }
    }.toString()

    fun assign(ids: List<Int>, manual: Map<Int,RoleVoice>, candidates: Map<VoiceType,List<RoleVoice>>,
               type: (Int)->VoiceType?): Map<Int,RoleVoice> {
        if (order.isEmpty()) return manual
        val result = manual.toMutableMap()
        val taken = manual.filterKeys { it in ids }.values.toMutableSet()
        for (id in ids.sorted()) {
            if (id in manual) continue
            val group = type(id) ?: continue
            val allowed = candidates[group].orEmpty()
            val best = order[group]?.firstOrNull { it in allowed && it !in taken } ?: continue
            result[id] = best
            taken.add(best)
        }
        return result
    }

    companion object {
        fun decode(json: String?) = runCatching {
            val data = JSONObject(json ?: "{}")
            VoicePriorityList(VoiceType.entries.associateWith { type ->
                val rows = data.optJSONArray(type.name) ?: JSONArray()
                List(rows.length()) { i ->
                    val row = rows.getJSONArray(i)
                    RoleVoice(row.getString(0),row.getInt(1))
                }.distinct()
            }.filterValues { it.isNotEmpty() })
        }.getOrDefault(VoicePriorityList())

        fun candidates(installed: List<VoicePack>, services: ServiceDirectory) =
            VoiceType.entries.associateWith { type ->
                buildList {
                    for (pack in installed) {
                        if (pack.voices.isEmpty()) {
                            if (pack.voiceType() == type) add(RoleVoice(pack.id,pack.defaultSid()))
                        } else for (v in pack.voices) {
                            if (v.language == "zh" && (v.gender == VoiceGender.MALE) == (type == VoiceType.M))
                                add(RoleVoice(pack.id,v.sid))
                        }
                    }
                    for (service in services.voices) {
                        for (v in requireNotNull(service.kind.tts).voices)
                            if (v.gender == type) add(service.role(v))
                    }
                }.distinct()
            }
    }
}

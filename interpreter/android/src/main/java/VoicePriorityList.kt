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

    // Only explicitly selected voices can introduce a paid service or a personal sample.
    fun routes(available: Map<VoiceType,List<RoleVoice>>, automatic: Map<VoiceType,List<RoleVoice>>,
               preference: VoiceType?): VoiceRoutes {
        val chosen = VoiceType.entries.associateWith { type ->
            order[type].orEmpty().filter { it in available[type].orEmpty() }
        }
        val ranked = VoiceType.entries.associateWith { type ->
            (chosen.getValue(type) + automatic[type].orEmpty().filter { it in available[type].orEmpty() }).distinct()
        }
        val unknown = if (preference == null)
            (chosen.values.flatten() + ranked.values.flatten()).distinct()
        else (ranked.getValue(preference) + ranked.filterKeys { it != preference }.values.flatten()).distinct()
        return VoiceRoutes(ranked,unknown,chosen.values.flatten().toSet())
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
                            if (pack.voiceType() == type) {
                                add(RoleVoice(pack.id,pack.defaultSid()))
                                for (sid in 0 until pack.speakers) add(RoleVoice(pack.id,sid))
                            }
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

internal data class VoiceRoutes(
    val ranked: Map<VoiceType,List<RoleVoice>>, val unknown: List<RoleVoice>, val explicit: Set<RoleVoice>
) {
    fun allocate(ids: List<Int>, pins: Map<Int,RoleVoice>, type: (Int)->VoiceType?): Map<Int,RoleVoice> {
        val result = pins.filterKeys { it in ids }.toMutableMap()
        // Reserve known voices before assigning unclassified speakers.
        for (id in ids.sorted().sortedBy { type(it) == null }) {
            if (id in result) continue
            val pool = ranked[type(id)].orEmpty().ifEmpty { unknown }
            val first = pool.minByOrNull { v -> result.values.count { it == v } } ?: continue
            result[id] = first
        }
        return result
    }

    fun next(requested: RoleVoice, tried: Set<RoleVoice>, reserved: Set<RoleVoice>): RoleVoice? {
        val pool = ranked.values.firstOrNull { requested in it } ?: unknown
        // An automatic pool can contain hundreds of SIDs backed by one broken model.
        val available = pool.filter { v ->
            v !in tried && (v in explicit || tried.none { it.packId == v.packId })
        }
        return available.firstOrNull { it !in reserved } ?: available.firstOrNull()
    }
}

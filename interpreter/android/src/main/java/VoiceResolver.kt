package app.interpreter.bili

// Pure selection with explicit inputs. Only the caller owns the saved bindings.
internal object VoiceResolver {
    fun resolve(
        ids: List<Int>, installed: List<VoicePack>, preferred: RoleVoice?,
        manual: Map<Int,RoleVoice>, config: CastConfig, services: ServiceDirectory,
        locks: VoiceLocks, personal: List<PersonalVoice>
    ): Map<Int,RoleVoice> {
        val retained = personal.filter { sample ->
            !sample.favorite && (sample.id == preferred?.packId || manual.values.any { it.packId == sample.id })
        }.map { it.pack() }
        val packs = installed + retained
        val cloud = services.cloud(preferred?.packId)
        // A provisional choice is not a manual pin. Resolve known registers first,
        // including when the second role is detected later in the video.
        fun type(id: Int) = config.type(id) ?: locks.types[id]
        val stable = locks.assigned.filter { (id,v) ->
            val expected = type(id)
            if (id !in ids || id in manual || v in manual.values) false
            else if (cloud != null) {
                val voice = cloud.kind.tts?.voice(v.sid)
                v.packId == preferred?.packId && voice != null && (expected == null || voice.gender == expected)
            } else packs.any { v.validFor(it) && (expected == null || it.voiceType() == expected) }
        }
        val fixed = stable.filterKeys { type(it) != null } + manual
        val known = ids.filter { type(it) != null }
        if (known.isEmpty() || known.size == ids.size)
            return mixedCastVoices(ids,packs,preferred,stable + manual,config,services,locks.types)
        val resolved = mixedCastVoices(known + manual.keys.filter { it in ids && it !in known },
            packs,preferred,fixed,config,services,locks.types)
        val provisional = stable.filter { (id,v) -> type(id) == null && v !in resolved.values }
        return mixedCastVoices(ids,packs,preferred,provisional + resolved + manual,config,services,locks.types)
    }
}

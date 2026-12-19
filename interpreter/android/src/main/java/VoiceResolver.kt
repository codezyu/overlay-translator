package app.interpreter.bili

// Pure selection with explicit inputs. Only the caller owns the saved bindings.
internal object VoiceResolver {
    fun resolve(
        ids: List<Int>, installed: List<VoicePack>, preferred: RoleVoice?,
        manual: Map<Int,RoleVoice>, config: CastConfig, services: ServiceDirectory,
        locks: VoiceLocks, personal: List<PersonalVoice>
    ): Map<Int,RoleVoice> {
        val stable = locks.assigned.filterValues { v ->
            if (services.cloud(preferred?.packId) != null) v.packId == preferred?.packId && services.accepts(v)
            else installed.any(v::validFor)
        }
        val retained = personal.filter { sample ->
            !sample.favorite && (sample.id == preferred?.packId || manual.values.any { it.packId == sample.id })
        }.map { it.pack() }
        return mixedCastVoices(ids,installed+retained,preferred,stable + manual,config,services,locks.types)
    }
}

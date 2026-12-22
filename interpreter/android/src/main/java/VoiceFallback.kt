package app.interpreter.bili

// Never opt the user into a cloud service or an unselected personal voice.
fun backupVoice(preferred:RoleVoice, failed:Set<String>, type:VoiceType?,
                packs:List<VoicePack>, allowPersonal:Boolean, reserved:Set<RoleVoice> = emptySet()):RoleVoice? {
    val choices = packs.filter { it.id !in failed }
    val usable = choices.any {
            preferred.validFor(it) && (allowPersonal || it.kind!=VoicePackKind.ZONOS)
        }
    val preferredType = choices.firstOrNull(preferred::validFor)?.voiceType()
    if (usable && preferred !in reserved && (type == null || preferredType == type)) return preferred
    val local = choices.filter { it.kind!=VoicePackKind.ZONOS }
        .sortedWith(compareByDescending<VoicePack> { type!=null && it.voiceType()==type }
            .thenByDescending { it.recommended })
    for (pack in local) {
        if (type!=null && pack.voiceType()!=type) continue
        val candidate = RoleVoice(pack.id,pack.defaultSid())
        if (candidate !in reserved) return candidate
        for (voice in pack.voices) {
            if (voice.language != "zh") continue
            val alternate = RoleVoice(pack.id,voice.sid)
            if (alternate !in reserved) return alternate
        }
    }
    return preferred.takeIf { usable } ?: local.firstOrNull()?.let { RoleVoice(it.id,it.defaultSid()) }
}

package app.interpreter.bili

// Never opt the user into a cloud service or an unselected personal voice.
fun backupVoice(preferred:RoleVoice, failed:Set<String>, type:VoiceType?,
                packs:List<VoicePack>, allowPersonal:Boolean):RoleVoice? {
    val choices = packs.filter { it.id !in failed }
    if (preferred.packId !in failed && choices.any {
            preferred.validFor(it) && (allowPersonal || it.kind!=VoicePackKind.ZONOS)
        }) return preferred
    val local = choices.filter { it.kind!=VoicePackKind.ZONOS }
        .sortedWith(compareByDescending<VoicePack> { type!=null && it.voiceType()==type }
            .thenByDescending { it.recommended })
        .firstOrNull() ?: return null
    return RoleVoice(local.id,local.defaultSid())
}

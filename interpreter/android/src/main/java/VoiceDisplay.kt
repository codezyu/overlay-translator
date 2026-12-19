package app.interpreter.bili

object VoiceDisplay {
    const val FAVORITE = "★ 收藏"
    const val DEEP = "◆ 增强"
    const val ACTIVE = "● 使用中"
    fun title(v:PersonalVoice,active:Boolean=false):String {
        val tags = listOfNotNull(
            DEEP.takeIf { v.owner.endsWith(":deep") },
            FAVORITE.takeIf { v.favorite },
            ACTIVE.takeIf { active }
        )
        return (listOf(v.name.removeSuffix(" · 增强版"))+tags).joinToString("  ")
    }

    // Presentation only. Never use names as storage, identity or playback keys.
    fun groups(voices:List<PersonalVoice>,selected:String?):List<List<PersonalVoice>> {
        val order = compareByDescending<PersonalVoice> { it.favorite }
            .thenByDescending { it.id==selected }.thenByDescending { it.owner.endsWith(":deep") }
            .thenByDescending { it.quality ?: 0.0 }
        return voices.groupBy { it.owner.removeSuffix(":deep").ifEmpty { it.id } }
            .values.groupBy { versions ->
                val v = versions.firstOrNull { !it.owner.endsWith(":deep") } ?: versions.first()
                val name = v.name.removeSuffix(" · 增强版").trim()
                when {
                    v.owner.isBlank() -> v.id
                    name.length<2 || name.startsWith("说话人") ||
                        name in setOf("旁白","主持人","采访者","受访者","嘉宾","解说","男声","女声") ->
                        v.owner.removeSuffix(":deep")
                    else -> "name:$name"
                }
            }.values.map { it.flatten().sortedWith(order) }
    }
}

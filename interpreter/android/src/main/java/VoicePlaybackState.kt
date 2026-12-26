package app.interpreter.bili

import java.io.File

// The request controls invalidation. Only the rendered voice describes what the listener hears.
data class PreparedSpeech(val file:File,val requested:RoleVoice,val rendered:RoleVoice,val reason:String?=null) {
    fun delete() = file.delete()
    fun invalidFor(wanted:RoleVoice,changed:Boolean,retry:Boolean) =
        changed || requested!=wanted || (retry && rendered!=wanted)
}

data class PlayingVoice(val index:Int,val role:Int?,val requested:RoleVoice,val rendered:RoleVoice,val default:RoleVoice,
                        val assigned:Boolean=false,val reason:String?=null) {
    fun describe(label:(RoleVoice)->String):String {
        val source = when {
            requested!=rendered && rendered==default -> "回退到候补"
            requested!=rendered -> "备用音色"
            assigned && rendered==default -> "角色音色（与自动选音相同）"
            rendered==default -> "自动配音"
            else -> "角色音色"
        }
        return listOfNotNull(reason.takeIf { requested!=rendered },source,label(rendered)).joinToString(" · ")
    }
}

class VoicePlaybackState {
    var current:PlayingVoice? = null
        private set
    private val observers = mutableSetOf<(PlayingVoice?)->Unit>()
    fun publish(value:PlayingVoice?) {
        if (value==current) return
        current=value
        observers.toList().forEach { it(value) }
    }
    fun observe(observer:(PlayingVoice?)->Unit) {
        observers.add(observer)
        observer(current)
    }
    fun remove(observer:(PlayingVoice?)->Unit) { observers.remove(observer) }
}

fun RoleVoice.playbackLabel(services:ServiceDirectory) =
    if (packId.isEmpty()) "系统中文语音" else cloudLabel(services) ?: label()

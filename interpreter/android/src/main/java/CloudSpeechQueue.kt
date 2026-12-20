package app.interpreter.bili

import android.os.Handler
import android.os.Looper
import java.io.File

internal class CloudSpeechQueue(private val synthesis:SpeechSynthesis, private val discard:(File)->Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var cloudJob: CloudSpeech? = null
    private val blocked = mutableMapOf<String,String>()

    fun clearFailures() = blocked.clear()
    fun cancel() {
        cloudJob?.cancel()
        cloudJob = null
    }

    fun submit(config:ServiceConfig?,target:RoleVoice,line:String,file:File,
               particleLimitMs:Int,active:()->Boolean,done:(Boolean,Int,String)->Unit) {
        val provider = config?.kind?.tts
        val selected = provider?.voice(target.sid)
        if (config == null || selected == null || !speakable(line)) {
            done(false,0,"云端音色不可用，请检查服务配置")
            return
        }
        val call = CloudSpeech()
        cloudJob = call
        val identity = "cloud-1|${config.engine}|${provider.model}|${selected.wireId}|${config.singapore}|${config.workspace}|$line"
        val suspended = blocked[target.packId]
        synthesis.workers.network.execute {
            if (!active()) return@execute
            var duration = 0
            val result = runCatching {
                synthesis.cached(identity,file,{ duration=it },particleLimitMs) {
                    if (suspended != null) throw CloudSpeechError(suspended,true)
                    call.render(config,target.sid,line,file)
                }
            }
            main.post {
                if (cloudJob !== call || !active()) {
                    discard(file)
                    return@post
                }
                cloudJob = null
                val error = result.exceptionOrNull() as? CloudSpeechError
                if (error?.suspendService == true) blocked[target.packId] = error.message.orEmpty()
                done(result.getOrDefault(false),duration,
                    config.name + " · " + (error?.message ?: "语音生成失败，请重试"))
            }
        }
    }
}

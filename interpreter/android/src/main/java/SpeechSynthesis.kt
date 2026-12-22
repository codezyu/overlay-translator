package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File


// The caller owns each scratch file. A late GPU completion must never write
// to the replacement job's output or deliver a second completion.
class SpeechSynthesis(private val app:Context) {
    private val main = Handler(Looper.getMainLooper())
    private val book = ReadingBook(app)
    private val cache = DubbingAudioCache(app.cacheDir)
    // Each native model is loaded, used and released on its own serial worker.
    internal val workers = SpeechWorkers()
    val localWork get() = workers.local
    // Only the synthesis thread touches the spare model. Keep the default engine
    // warm and close the spare before loading a different pack.
    private var spare: SherpaTts? = null
    private var spareId: String? = null
    fun releaseSpare() = workers.alternate.execute { closeSpare() }

    private fun closeSpare() {
        spare?.close()
        spare = null
        spareId = null
    }

    private fun alternate(pack: VoicePack): SherpaTts {
        if (spareId != pack.id) {
            closeSpare()
            val dir = VoicePackStore(app).installedDir(pack) ?: error("音色包不可用")
            spare = SherpaTts(pack,dir)
            spareId = pack.id
        }
        return requireNotNull(spare)
    }

    fun cached(identity:String,out:File,measured:(Int)->Unit,particleLimitMs:Int=0,generate:()->Boolean) =
        cache.render(identity,out,generate) && SpeechOutput.prepare(out,particleLimitMs,measured)

    fun local(pack:VoicePack,primary:SherpaTts?,target:RoleVoice,line:String,out:File,
              urgent:Boolean,particleLimitMs:Int,active:()->Boolean,done:(Boolean,Boolean,Int)->Unit) {
        val personal = pack.kind==VoicePackKind.ZONOS
        val executor = when {
            personal -> workers.personal
            primary != null -> localWork
            else -> workers.alternate
        }
        executor.execute {
            if (!active()) return@execute
            var duration = 0
            val result = runCatching {
                val text = if (personal) personalReading(line) else book.render(line,pack.id)
                val identity = localSpeechKey(pack,target.sid,text)
                cached(identity,out,{ duration=it },particleLimitMs) {
                    if (personal) {
                        PersonalVoices.render(pack.id,text,out,
                            if (urgent) VoicePriority.CURRENT else VoicePriority.NEXT,active)
                        true
                    } else {
                        val tts = primary ?: alternate(pack)
                        target.validFor(pack) && target.sid in 0 until maxOf(1,tts.speakers) &&
                            tts.synthesize(text,target.sid,out)
                    }
                }
            }
            main.post {
                if (!active()) workers.discard(out)
                else done(result.getOrDefault(false),result.exceptionOrNull() is java.util.concurrent.TimeoutException,duration)
            }
        }
    }

    fun close() {
        workers.close()
    }
}

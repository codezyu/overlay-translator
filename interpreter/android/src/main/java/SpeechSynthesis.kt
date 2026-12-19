package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File


// The caller owns each scratch file. A late GPU completion must never write
// to the replacement job's output or deliver a second completion.
class SpeechSynthesis(private val app:Context) {
    private val main = Handler(Looper.getMainLooper())
    private val book = ReadingBook(app)
    private val cache = DubbingAudioCache(app.cacheDir)
    // 本地音色的加载、合成、释放都排在这一个线程上，避免并发使用同一个原生 OfflineTts。
    internal val workers = SpeechWorkers()
    val localWork get() = workers.local
    private var retryPersonalAt = 0L
    // Only the synthesis thread touches the spare model. Keep the default engine
    // warm and close the spare before loading a different pack.
    private var spare: SherpaTts? = null
    private var spareId: String? = null
    fun releaseSpare() {
        spare?.close()
        spare = null
        spareId = null
    }

    private fun alternate(pack: VoicePack): SherpaTts {
        if (spareId != pack.id) {
            releaseSpare()
            val dir = VoicePackStore(app).installedDir(pack) ?: error("音色包不可用")
            spare = SherpaTts(pack,dir)
            spareId = pack.id
        }
        return requireNotNull(spare)
    }

    fun retryPersonal() { retryPersonalAt = 0L }
    fun personalReady() = SystemClock.elapsedRealtime() >= retryPersonalAt

    fun cached(identity:String,out:File,measured:(Int)->Unit,generate:()->Boolean) =
        cache.render(identity,out,generate) && SpeechOutput.prepare(out,measured)

    fun local(pack:VoicePack,primary:SherpaTts?,target:RoleVoice,line:String,out:File,
              urgent:Boolean,active:()->Boolean,done:(Boolean,Boolean,Int)->Unit) {
        val personal = pack.kind==VoicePackKind.ZONOS
        if (personal && !personalReady()) return done(false,true,0)
        val expired = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeout = Runnable {
            if (active()) {
                expired.set(true)
                retryPersonalAt = SystemClock.elapsedRealtime()+45000
                done(false,true,0)
            }
        }
        if (personal) main.postDelayed(timeout,if (urgent) 8000L else 18000L)
        val executor = if (personal) workers.personal else localWork
        executor.execute {
            if (!active()) return@execute
            var duration = 0
            val ok = runCatching {
                val text = book.render(line,pack.id)
                val identity = "sherpa-1.13.8|${pack.id}|${pack.files}|${target.sid}|$text"
                cached(identity,out,{ duration=it }) {
                    if (personal) {
                        PersonalVoices.render(pack.id,text,out,
                            if (urgent) VoicePriority.CURRENT else VoicePriority.NEXT) { !expired.get() && active() }
                        true
                    } else {
                        val tts = primary ?: alternate(pack)
                        target.validFor(pack) && target.sid in 0 until maxOf(1,tts.speakers) &&
                            tts.synthesize(text,target.sid,out)
                    }
                }
            }.getOrDefault(false)
            main.post {
                main.removeCallbacks(timeout)
                if (expired.get() || !active()) workers.discard(out) else done(ok,false,duration)
            }
        }
    }

    fun close() {
        workers.close()
    }
}

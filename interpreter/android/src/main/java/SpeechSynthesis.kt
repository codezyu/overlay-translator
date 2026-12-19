package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors

// The caller owns each scratch file. A late GPU completion must never write
// to the replacement job's output or deliver a second completion.
class SpeechSynthesis(private val app:Context) {
    private val main = Handler(Looper.getMainLooper())
    private val book = ReadingBook(app)
    private val cache = DubbingAudioCache(app.cacheDir)
    // 本地音色的加载、合成、释放都排在这一个线程上，避免并发使用同一个原生 OfflineTts。
    val localWork = Executors.newSingleThreadExecutor { r ->
        Thread(r, "interpreter-tts").apply { isDaemon = true }
    }

    // GPU work may block on a WebView. Keep local ONNX fallback independent.
    private val personalWork = Executors.newSingleThreadExecutor()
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
        val text = book.render(line,pack.id)
        val identity = "sherpa-1.13.8|${pack.id}|${pack.files}|${target.sid}|$text"
        val personal = pack.kind==VoicePackKind.ZONOS
        if (personal && !personalReady()) return done(false,true,0)
        var expired = false
        val timeout = Runnable {
            if (active()) {
                expired = true
                retryPersonalAt = SystemClock.elapsedRealtime()+45000
                done(false,true,0)
            }
        }
        if (personal) main.postDelayed(timeout,if (urgent) 8000L else 18000L)
        val executor = if (personal) personalWork else localWork
        executor.execute {
            if (!active()) return@execute
            var duration = 0
            val ok = runCatching {
                cached(identity,out,{ duration=it }) {
                    if (personal) {
                        PersonalVoices.render(pack.id,text,out)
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
                if (expired || !active()) out.delete() else done(ok,false,duration)
            }
        }
    }

    fun close() {
        personalWork.shutdown()
        localWork.shutdown()
    }
}

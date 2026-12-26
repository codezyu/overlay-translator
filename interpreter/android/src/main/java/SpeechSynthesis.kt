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
    private val store = VoicePackStore(app)
    private val cache = DubbingAudioCache(app.cacheDir)
    // Each native model is loaded, used and released on its own serial worker.
    internal val workers = SpeechWorkers()
    val localWork get() = workers.local
    private val lanes = LocalVoiceLanes()
    private val engines = arrayOfNulls<SherpaTts>(2)
    private val packs = arrayOfNulls<String>(2)
    private val memory = app.getSystemService(android.app.ActivityManager::class.java)
    private val capable = !memory.isLowRamDevice && Runtime.getRuntime().availableProcessors() >= 6
    private var checkAt = 0L
    private var headroom = false

    private fun canOverlap(): Boolean {
        if (!capable) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= checkAt) {
            val info = android.app.ActivityManager.MemoryInfo()
            memory.getMemoryInfo(info)
            headroom = !info.lowMemory && info.totalMem >= 5_000_000_000L &&
                info.availMem-info.threshold >= 1_200_000_000L
            checkAt = now+3000
        }
        return headroom
    }

    private fun executor(slot:Int) = if (slot==0) workers.alternate else localWork
    fun releaseSpare() {
        lanes.reset()
        for (slot in engines.indices) executor(slot).execute { release(slot) }
    }

    private fun release(slot:Int) {
        engines[slot]?.close()
        engines[slot] = null
        packs[slot] = null
    }

    // Each slot is owned exclusively by its serial executor, including teardown.
    private fun engine(pack: VoicePack, slot:Int): SherpaTts {
        if (packs[slot] != pack.id) {
            release(slot)
            val dir = VoicePackStore(app).installedDir(pack) ?: error("音色包不可用")
            engines[slot] = SherpaTts(pack,dir)
            packs[slot] = pack.id
        }
        return requireNotNull(engines[slot])
    }

    fun cached(identity:String,out:File,measured:(Int)->Unit,particleLimitMs:Int=0,generate:()->Boolean) =
        cache.render(identity,out,generate) && SpeechOutput.prepare(out,particleLimitMs,measured)

    fun local(pack:VoicePack,primary:SherpaTts?,target:RoleVoice,line:String,out:File,
              urgent:Boolean,particleLimitMs:Int,parallel:Boolean=true,original:String=line,active:()->Boolean,done:(Boolean,Boolean,Int)->Unit) {
        val personal = pack.kind==VoicePackKind.ZONOS
        val slot = if (personal || primary != null) -1 else
            lanes.acquire(pack.id,parallel && canOverlap(),pack.bytes <= 180_000_000L && pack.kind != VoicePackKind.KOKORO)
        val executor = when {
            personal -> workers.personal
            primary != null -> localWork
            else -> executor(slot)
        }
        executor.execute {
            if (!active()) {
                if (slot>=0) main.post { lanes.finish(slot) }
                return@execute
            }
            var duration = 0
            val result = runCatching {
                val helper = EnglishAssist.select(pack,original) { store.installedDir(it)!=null }
                if (helper!=null) {
                    val key = "english-v1|" + helper.id + "|" + localSpeechKey(pack,target.sid,original)
                    val ok = runCatching {
                        cached(key,out,{ duration=it },particleLimitMs) {
                            (primary ?: engine(pack,slot)).mixed(original,helper,target.sid,out,active)
                        }
                    }.getOrDefault(false)
                    if (ok || !active()) return@runCatching ok
                }
                val text = if (personal) personalReading(line) else book.render(line,pack.id)
                val identity = localSpeechKey(pack,target.sid,text)
                cached(identity,out,{ duration=it },particleLimitMs) {
                    if (personal) {
                        PersonalVoices.render(pack.id,text,out,
                            if (urgent) VoicePriority.CURRENT else VoicePriority.NEXT,active)
                        true
                    } else {
                        val tts = primary ?: engine(pack,slot)
                        target.validFor(pack) && target.sid in 0 until maxOf(1,tts.speakers) &&
                            tts.synthesize(text,target.sid,out)
                    }
                }
            }
            main.post {
                if (slot>=0) lanes.finish(slot)
                if (!active()) workers.discard(out)
                else done(result.getOrDefault(false),result.exceptionOrNull() is java.util.concurrent.TimeoutException,duration)
            }
        }
    }

    fun close() {
        releaseSpare()
        workers.close()
    }
}

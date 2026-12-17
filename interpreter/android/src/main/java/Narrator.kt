package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.Executors

class Narrator(context: Context, private val onChoice: (VoiceChoice) -> Unit,
               private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cache = context.cacheDir
    private val ready = mutableMapOf<Int, File>()
    private val failed = mutableSetOf<Int>()
    private var pending: Job? = null
    private data class Job(val index: Int, val file: File)
    private var engineReady = false
    private var closed = false
    private var track: Track? = null
    private var queue: SpeechQueue? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var jumps = -1
    private var playing = false
    private var pace = VoicePace()
    private var rate = 1.0
    private var now = 0L
    private val app = context.applicationContext
    private var speech: ChineseSpeech? = null
    private var local: SherpaTts? = null
    private var localSid = 0
    private var localToken = 0

    // 本地音色的加载、合成、释放都排在这一个线程上，避免并发使用同一个原生 OfflineTts。
    private val localWork = Executors.newSingleThreadExecutor { r ->
        Thread(r, "interpreter-tts").apply { isDaemon = true }
    }

    init {
        val saved = app.savedVoice()
        val packId = localPackId(saved.engine)
        if (packId != null) {
            val pack = VoicePackCatalog.byId(packId)
            if (pack != null && VoicePackStore(app).installedDir(pack) != null) {
                connectLocal(saved, packId)
            } else {
                status("本地音色包不可用，已切回系统语音")
                connect(VoiceChoice())
            }
        } else {
            val installed = saved.engine == null || app.speechEngines().containsKey(saved.engine)
            connect(if (installed) saved else VoiceChoice())
        }
    }

    private fun connect(requested: VoiceChoice) {
        localToken++
        engineReady = false
        speech?.close()
        speech = ChineseSpeech(app, requested.engine) { session, ok ->
            if (closed || session !== speech) return@ChineseSpeech
            val choice = requested.availableIn(session.options.map { it.name })
            when {
                ok && session.select(choice.name) -> initialize(choice)
                ok && choice.name != null && session.select(null) -> initialize(VoiceChoice(choice.engine))
                choice.engine != null -> {
                    session.close()
                    connect(VoiceChoice())
                }
                else -> status("系统中文语音不可用，请选择其他引擎或安装中文语音包")
            }
        }
    }

    fun use(choice: VoiceChoice, session: ChineseSpeech) {
        reset()
        localToken++
        engineReady = false
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
        speech?.close()
        speech = session
        app.saveVoice(choice)
        initialize(choice)
    }

    fun useLocal(pack: VoicePack, sid: Int) {
        if (closed) return
        val choice = VoiceChoice(localEngine(pack.id), sid.toString())
        connectLocal(choice, pack.id)
    }

    private fun connectLocal(requested: VoiceChoice, packId: String) {
        reset()
        engineReady = false
        speech?.close()
        speech = null
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
        val token = ++localToken
        val sid = requested.name?.toIntOrNull() ?: 0
        status("正在加载本地音色…")
        localWork.execute {
            val pack = VoicePackCatalog.byId(packId)
            val store = VoicePackStore(app)
            val loaded = pack?.let { p ->
                store.installedDir(p)?.let { dir -> runCatching { SherpaTts(p, dir) } }
            }
            main.post {
                if (closed || token != localToken) {
                    loaded?.getOrNull()?.let { stale -> localWork.execute { stale.close() } }
                    return@post
                }
                val tts = loaded?.getOrNull()
                if (tts == null) {
                    val reason = loaded?.exceptionOrNull()?.message
                    if (pack == null) status("本地音色包不存在，已切回系统语音")
                    else if (store.installedDir(pack) == null) {
                        store.invalidate(pack)
                        status("本地音色包文件不完整，请重新下载")
                    } else status("本地音色包加载失败：${reason ?: "未知错误"}，已切回系统语音")
                    connect(VoiceChoice())
                    return@post
                }
                local = tts
                localSid = sid.coerceIn(0, maxOf(0, tts.speakers - 1))
                engineReady = true
                val choice = VoiceChoice(localEngine(packId), localSid.toString())
                app.saveVoice(choice)
                onChoice(choice)
                status(if (tts.speakers > 1) "本地音色已就绪 · 说话人 ${localSid + 1}" else "本地音色已就绪")
            }
        }
    }

    private fun initialize(choice: VoiceChoice) {
        onChoice(choice)
        speech?.engine?.setOnUtteranceProgressListener(object: UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = finish(id,true)
            override fun onError(id: String) = finish(id,false)
        })
        engineReady = true
        status("系统中文语音已就绪")
    }

    private fun finish(id: String, ok: Boolean) {
        main.post {
            val job = pending
            if (job == null || id != job.file.name) {
                File(cache, id).delete()
                return@post
            }
            pending = null
            if (ok && job.file.length()>0) {
                if (ready.isEmpty()) status("中文语音已生成，等待字幕时间点")
                ready[job.index] = job.file
            }
            else {
                job.file.delete()
                failed.add(job.index)
                status("第 ${job.index+1} 条合成失败，请检查中文语音")
            }
        }
    }

    private fun releaseLine() {
        player?.release()
        player = null
        prepared = false
    }

    fun reset() {
        releaseLine()
        if (engineReady) speech?.engine?.stop()
        pending?.file?.delete()
        pending = null
        ready.values.forEach { it.delete() }
        ready.clear()
        failed.clear()
        pace = VoicePace()
        queue = null
        track = null
        jumps = -1
    }

    private fun prepareAhead(t: Track, cursor: Int) {
        if (pending != null) return
        val i = (cursor until minOf(t.lines.size,cursor+4)).firstOrNull {
            it !in ready && it !in failed
        } ?: return
        val file = try {
            File.createTempFile("voice-", ".wav",cache)
        } catch (_:java.io.IOException) {
            failed.add(i)
            status("无法写入配音缓存，请检查可用空间")
            return
        }
        pending = Job(i,file)
        if (ready.isEmpty()) status("正在合成第 ${i+1} 条中文语音")
        val line = t.lines[i]
        val localTts = local
        if (localTts != null) {
            val sid = localSid
            localWork.execute {
                val ok = runCatching { localTts.synthesize(line, sid, file) }.getOrDefault(false)
                finish(file.name, ok)
            }
            return
        }
        val system = speech
        if (system == null || system.engine.synthesizeToFile(line,android.os.Bundle(),file,file.name) != TextToSpeech.SUCCESS)
            finish(file.name,false)
    }

    fun sync(t: Track, index: Int, ms: Long, running: Boolean, seeks: Int,
             speed: Double, ended: Boolean) {
        if (!engineReady || closed) return
        if (track !== t || seeks != jumps) {
            reset()
            track = t
            jumps = seeks
            queue = SpeechQueue(t.bounds, index, ms)
        }
        val q = queue ?: return
        now = ms
        rate = speed
        playing = running || ended
        while (q.next in failed) q.advance()
        ready.keys.filter { it < q.next }.forEach { ready.remove(it)?.delete() }
        prepareAhead(t, q.next)
        if (!playing) {
            pause()
            return
        }
        if (!q.due(ms)) return
        val file = ready[q.next] ?: return
        val existing = player
        if (existing != null) {
            if (prepared) follow(existing, q)
            return
        }
        val p = MediaPlayer()
        player = p
        p.setOnPreparedListener {
            if (player === it) {
                prepared = true
                if (playing) follow(it, q)
            }
        }
        p.setOnCompletionListener {
            if (player === it) {
                releaseLine()
                q.advance()
            }
        }
        p.setOnErrorListener { mp,_,_ ->
            if (player === mp) failPlayback(q)
            true
        }
        try {
            p.setDataSource(file.absolutePath)
            p.prepareAsync()
        } catch (_:Exception) { failPlayback(q) }
    }

    fun finishing(ms: Long): Boolean = queue?.due(ms) == true

    fun lag(): Long {
        val p = player
        // Do not freeze the video for a missing TTS callback or a failed engine.
        if (p == null || !prepared) return queue?.let {
            if (it.next in ready) it.lag(now,0,0) else 0L
        } ?: 0L
        return queue?.lag(now, p.currentPosition, p.duration) ?: 0L
    }

    private fun follow(p: MediaPlayer, q: SpeechQueue) {
        try {
            val lag = q.lag(now, p.currentPosition, p.duration)
            val multiplier = pace.approach(q.speed(p.duration, 1.0, lag), android.os.SystemClock.elapsedRealtime())
            val speed = (multiplier * rate).coerceIn(0.5, 2.0).toFloat()
            if (!p.isPlaying || kotlin.math.abs(p.playbackParams.speed-speed)>0.01f) {
                val starting = !p.isPlaying
                p.playbackParams=android.media.PlaybackParams().setPitch(1f).setSpeed(speed)
                if (starting) {
                    p.start()
                    status("正在朗读第 ${q.next+1} 条中文配音")
                }
            }
        } catch (_:RuntimeException) { failPlayback(q) }
    }

    private fun failPlayback(q: SpeechQueue) {
        releaseLine()
        status("第 ${q.next+1} 条配音播放失败")
        q.advance()
    }

    fun pause() {
        playing=false
        if (prepared) player?.let { if (it.isPlaying) it.pause() }
    }

    fun close() {
        closed=true
        localToken++
        reset()
        speech?.close()
        speech = null
        local?.let { old ->
            local = null
            localWork.execute { old.close() }
        }
        localWork.shutdown()
    }
}

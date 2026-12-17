package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File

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
    private lateinit var speech: ChineseSpeech
    private val engine get() = speech.engine

    init {
        val saved = app.savedVoice()
        val installed = saved.engine == null || app.speechEngines().containsKey(saved.engine)
        connect(if (installed) saved else VoiceChoice())
    }

    private fun connect(requested: VoiceChoice) {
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
        speech.close()
        speech = session
        app.saveVoice(choice)
        initialize(choice)
    }

    private fun initialize(choice: VoiceChoice) {
        onChoice(choice)
        engine.setOnUtteranceProgressListener(object: UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) = finish(id,true)
            override fun onError(id: String) = finish(id,false)
        })
        engineReady = true
        status("系统中文语音已就绪")
    }

    private fun finish(id: String, ok: Boolean) {
        main.post {
            val job = pending ?: return@post
            if (id != job.file.name) return@post
            pending = null
            if (ok && job.file.length()>0) {
                if (ready.isEmpty()) status("中文语音已生成，等待字幕时间点")
                ready[job.index] = job.file
            }
            else {
                job.file.delete()
                failed.add(job.index)
                status("第 ${job.index+1} 条合成失败，请检查系统中文语音")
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
        if (engineReady) engine.stop()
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
        if (engine.synthesizeToFile(t.lines[i],android.os.Bundle(),file,file.name) != TextToSpeech.SUCCESS)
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
        reset()
        speech.close()
    }
}

package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale

class Narrator(context: Context, private val status: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val cache = context.cacheDir
    private val ready = mutableMapOf<Int, File>()
    private val failed = mutableSetOf<Int>()
    private var pending: Job? = null
    private data class Job(val index: Int, val file: File)
    private var engineReady = false
    private var closed = false
    private var track: Track? = null
    private var current = -1
    private var player: MediaPlayer? = null
    private var prepared = false
    private var completed = false
    private var jumps = -1
    private var cursor = 0
    private var playing = false
    private var time = 0L
    private var rate = 1.0
    private val engine: TextToSpeech = TextToSpeech(context.applicationContext) { code ->
        main.post { initialize(code) }
    }

    private fun initialize(code: Int) {
        if (closed) return
        if (code != TextToSpeech.SUCCESS || engine.setLanguage(Locale.SIMPLIFIED_CHINESE)<0) {
            status("系统中文语音不可用，请在系统 TTS 设置中安装中文语音")
            return
        }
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
        completed = false
    }

    fun reset() {
        releaseLine()
        if (engineReady) engine.stop()
        pending?.file?.delete()
        pending = null
        ready.values.forEach { it.delete() }
        ready.clear()
        failed.clear()
        current = -1
        cursor = 0
        track = null
        jumps = -1
    }

    private fun prepareAhead(t: Track) {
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

    fun sync(t: Track, index: Int, ms: Long, running: Boolean, seeks: Int, speed: Double) {
        if (!engineReady || closed) return
        if (track !== t || seeks != jumps) {
            reset()
            track = t
            jumps = seeks
        }
        time = ms
        rate = speed
        playing = running
        if (current != index) {
            releaseLine()
            current = index
        }
        if (index >= 0) cursor = index
        while (cursor<t.lines.size && t.bounds[cursor*2+1]<=ms) cursor++
        ready.keys.filter { it !in cursor-1..cursor+3 }.forEach { ready.remove(it)?.delete() }
        prepareAhead(t)
        if (!playing) {
            pause()
            return
        }
        if (index < 0 || completed) return
        val file = ready[index] ?: return
        if (player == null) {
            val p = MediaPlayer()
            player = p
            p.setOnPreparedListener { if (player===it) { prepared=true; if (playing) follow(it,t) } }
            p.setOnCompletionListener { if (player===it) completed=true }
            p.setOnErrorListener { mp,_,_ ->
                if (player===mp) failPlayback()
                true
            }
            try {
                p.setDataSource(file.absolutePath)
                p.prepareAsync()
            } catch (_:Exception) { failPlayback() }
        } else if (prepared) follow(player!!,t)
    }

    private fun follow(p: MediaPlayer,t: Track) {
        try {
            val plan=align(p.duration,t.bounds[current*2],t.bounds[current*2+1],time,rate)
            if (plan==null) {
                if (p.isPlaying) p.pause()
                completed=true
                return
            }
            if (kotlin.math.abs(p.currentPosition-plan.offset)>220) p.seekTo(plan.offset.toLong(),MediaPlayer.SEEK_CLOSEST)
            if (!p.isPlaying || kotlin.math.abs(p.playbackParams.speed-plan.speed)>0.01f) {
                p.playbackParams=android.media.PlaybackParams().setPitch(1f).setSpeed(plan.speed)
                p.start()
                status("已启动第 ${current+1} 条中文配音")
            }
        } catch (_:RuntimeException) { failPlayback() }
    }

    private fun failPlayback() {
        releaseLine()
        completed=true
        status("第 ${current+1} 条配音播放失败")
    }

    fun pause() {
        playing=false
        if (prepared) player?.let { if (it.isPlaying) it.pause() }
    }

    fun close() {
        closed=true
        reset()
        engine.shutdown()
    }
}

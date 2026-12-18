package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executor

// The webpage can be suspended by Android. Use the DASH audio clock while it is hidden.
// All player state and callbacks are confined to the main looper.
class BackgroundAudio(private val app: Context, private val worker: Executor) {
    private val main = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var epoch = 0
    private var deadline = 0L
    private var started = false
    var active = false
        private set
    var ready = false
        private set
    var ended = false
        private set
    var failed = false
        private set
    var position = 0L
        private set
    var duration = 0L
        private set
    var rate = 1.0
        private set

    fun open(item: Clip, cookie: String?, time: Long, speed: Double, volume: Double) {
        close()
        val token = epoch
        active = true
        failed = false
        position = time
        duration = item.durationMs
        rate = speed.coerceIn(0.5,2.0)
        deadline = SystemClock.elapsedRealtime()+20000
        worker.execute {
            val source = runCatching {
                val cached = listOf("asr-audio","multi-speaker").map { File(app.cacheDir,"$it/${item.cid}") }
                    .firstNotNullOfOrNull { dir ->
                        val path = File(dir,"audio.m4a")
                        val size = runCatching { File(dir,"audio.ready").readText().substringAfter('\t').trim().toLong() }.getOrNull()
                        path.absolutePath.takeIf { size != null && size > 0 && path.length() == size }
                    }
                cached ?: Bili.audio(item,cookie).first().url
            }.getOrNull()
            main.post {
                if (token != epoch) return@post
                if (source == null) { failed = true; return@post }
                runCatching {
                    val mp = MediaPlayer()
                    player = mp
                    mp.setOnErrorListener { p,_,_ -> if (p === player) failed = true; true }
                    mp.setOnCompletionListener { p -> if (p === player) { ended = true; position = duration } }
                    mp.setOnSeekCompleteListener { p -> if (p === player) ready = true }
                    mp.setOnPreparedListener { p ->
                        if (p === player) runCatching {
                            duration = p.duration.toLong().takeIf { it > 0 } ?: duration
                            if (time > 0) p.seekTo(time,MediaPlayer.SEEK_CLOSEST) else ready = true
                        }.onFailure { failed = true }
                    }
                    mp.setVolume(volume.toFloat(),volume.toFloat())
                    if (source.startsWith("/")) mp.setDataSource(source)
                    else mp.setDataSource(app,android.net.Uri.parse(source),mapOf("Referer" to "https://www.bilibili.com/","User-Agent" to Bili.PLAYER_UA))
                    mp.prepareAsync()
                }.onFailure { failed = true }
            }
        }
    }

    fun poll() {
        if (!ready && SystemClock.elapsedRealtime() > deadline) failed = true
        if (ready && !ended) runCatching { position = player!!.currentPosition.toLong().coerceAtLeast(0) }
            .onFailure { failed = true }
    }

    fun play(value: Boolean) {
        if (!ready || ended || started == value) return
        val mp = player ?: return
        runCatching {
            if (value) {
                if (rate == 1.0) mp.start()
                else mp.playbackParams = PlaybackParams().setPitch(1f).setSpeed(rate.toFloat())
            } else mp.pause()
            started = value
        }.onFailure { failed = true }
    }

    fun close() {
        epoch++
        val old = player
        player = null
        active = false
        ready = false
        started = false
        ended = false
        runCatching { old?.release() }
    }
}

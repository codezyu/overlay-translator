package app.interpreter.bili

import android.content.Context
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executor

// The hidden WebView may be suspended. The DASH audio player normally owns time.
// When narration is available its clock can continue while audio reconnects.
class BackgroundAudio(private val app: Context, private val worker: Executor) {
    private val main = Handler(Looper.getMainLooper())
    private fun now() = SystemClock.elapsedRealtime()
    private var player: MediaPlayer? = null
    private var epoch = 0
    private var deadline = 0L
    private var lastProgress = 0L
    private var started = false
    private var nativeReady = false
    private var desired = false
    private var canNarrate = false
    private var exhausted = false
    private var sources = emptyList<String>()
    private var lookup: (() -> Unit)? = null
    private lateinit var clock: BackgroundClock
    private var volume = 0f
    var active = false
        private set
    val ready get() = active && (nativeReady || canNarrate)
    val failed get() = active && exhausted && !canNarrate
    val narrationOnly get() = active && exhausted && canNarrate
    var ended = false
        private set
    val position get() = if (active) clock.position else 0L
    var duration = 0L
        private set
    val rate get() = if (active) clock.rate else 1.0

    fun setVolume(value: Double) {
        volume = value.toFloat().coerceIn(0f,1f)
        if (nativeReady) runCatching { player?.setVolume(volume,volume) }
    }

    fun open(item: Clip, cookie: String?, time: Long, speed: Double, volume: Double, narration: Boolean) {
        close()
        active = true
        duration = item.durationMs
        canNarrate = narration && duration > time
        this.volume = volume.toFloat()
        clock = BackgroundClock(time,duration,speed.coerceIn(0.5,2.0),now())
        val token = epoch
        fun resolve(local: Boolean) {
            deadline = now() + 20000
            worker.execute {
                val choices = runCatching {
                    if (local) {
                        listOf("asr-audio","multi-speaker").mapNotNull { folder ->
                            val dir = File(app.cacheDir,"$folder/${item.cid}")
                            val path = File(dir,"audio.m4a")
                            val size = runCatching { File(dir,"audio.ready").readText().substringAfter('\t').trim().toLong() }.getOrNull()
                            path.absolutePath.takeIf { size != null && size > 0 && path.length() == size }
                        }
                    } else backgroundSources(Bili.audio(item,cookie))
                }.getOrDefault(emptyList())
                main.post {
                    if (token != epoch || !active || exhausted || player != null || ended) return@post
                    sources = choices
                    nextSource()
                }
            }
        }
        lookup = { resolve(false) }
        resolve(true)
    }

    private fun releasePlayer() {
        val old = player
        player = null
        started = false
        nativeReady = false
        runCatching { old?.release() }
    }

    private fun nextSource() {
        releasePlayer()
        val source = sources.firstOrNull()
        if (source == null) {
            val fetch = lookup
            lookup = null
            if (fetch != null) fetch() else exhausted = true
            return
        }
        sources = sources.drop(1)
        deadline = now() + 10000
        runCatching {
            val mp = MediaPlayer()
            player = mp
            mp.setOnErrorListener { p,_,_ -> retry(p); true }
            mp.setOnCompletionListener { p ->
                if (p === player && nativeReady) {
                    ended = true
                    clock.sync(duration.takeIf { it > 0 } ?: position,now())
                }
            }
            mp.setOnSeekCompleteListener { p -> if (p === player) prepared(p) }
            mp.setOnPreparedListener { p ->
                if (p === player) runCatching {
                    duration = p.duration.toLong().takeIf { it > 0 } ?: duration
                    if (canNarrate) clock.tick(now())
                    if (position > 0) p.seekTo(position,MediaPlayer.SEEK_CLOSEST) else prepared(p)
                }.onFailure { retry(p) }
            }
            if (canNarrate) mp.setAudioAttributes(narrationAttributes)
            mp.setVolume(volume,volume)
            if (source.startsWith("/")) mp.setDataSource(source)
            else mp.setDataSource(app,android.net.Uri.parse(source),mapOf(
                "Referer" to "https://www.bilibili.com/", "User-Agent" to Bili.PLAYER_UA, "Accept-Encoding" to "identity"))
            mp.prepareAsync()
        }.onFailure { nextSource() }
    }

    private fun prepared(mp: MediaPlayer) {
        if (mp !== player || ended) return
        mp.setVolume(volume,volume)
        nativeReady = true
        lastProgress = now()
        play(desired)
    }

    private fun retry(mp: MediaPlayer) {
        // Do not replace a player from inside its own error callback.
        main.post { if (mp === player && !ended) nextSource() }
    }

    fun poll() {
        if (!active || ended) return
        val time = now()
        if (!nativeReady) {
            if (canNarrate) {
                clock.tick(time)
                ended = clock.ended
            }
            if (!ended && !exhausted && time > deadline) {
                if (player == null) exhausted = true else nextSource()
            }
            return
        }
        val mp = player ?: return
        runCatching {
            val value = mp.currentPosition.toLong().coerceAtLeast(0)
            if (!started || value > position) lastProgress = time
            if (started && time-lastProgress > 5000) {
                nextSource()
            } else {
                clock.sync(value,time)
            }
        }.onFailure { retry(mp) }
    }

    fun play(value: Boolean) {
        if (!active || ended) return
        desired = value
        if (!nativeReady) {
            clock.play(value && canNarrate,now())
            return
        }
        if (started == value) return
        val mp = player ?: return
        runCatching {
            if (value) {
                lastProgress = now()
                if (rate != 1.0) mp.playbackParams = PlaybackParams().setPitch(1f).setSpeed(rate.toFloat())
                mp.start()
            } else mp.pause()
            started = value
        }.onFailure { retry(mp) }
    }

    fun close() {
        epoch++
        releasePlayer()
        sources = emptyList()
        lookup = null
        active = false
        desired = false
        exhausted = false
        canNarrate = false
        ended = false
    }
}

package app.interpreter.bili

import android.media.MediaPlayer
import android.media.PlaybackParams

// 把 MediaPlayer 包成 LineAudioPlayer；回调仍回到纯状态机 LinePlayback。
internal class MediaLinePlayer(private val callback: LinePlaybackCallback) : LineAudioPlayer {
    private val mp = MediaPlayer().apply { setAudioAttributes(narrationAttributes) }

    init {
        mp.setOnPreparedListener { callback.onPrepared(this) }
        mp.setOnCompletionListener { callback.onCompletion(this) }
        mp.setOnErrorListener { _, _, _ ->
            callback.onError(this)
            true
        }
    }

    override fun setGain(value: Float) = mp.setVolume(value,value)

    override fun setDataSource(path: String) {
        mp.setDataSource(path)
    }

    override fun prepareAsync() {
        mp.prepareAsync()
    }

    override fun duration(): Int = runCatching { mp.duration }.getOrDefault(0)

    override fun currentPosition(): Int = runCatching { mp.currentPosition }.getOrDefault(0)

    override fun isPlaying(): Boolean = runCatching { mp.isPlaying }.getOrDefault(false)

    override fun startWithSpeed(speed: Float) {
        // 已准备好的 MediaPlayer 写入非零语速（音调 1.0）即开始播放；只在这里写一次参数。
        mp.playbackParams = PlaybackParams().setPitch(1f).setSpeed(speed)
    }

    override fun resume() {
        mp.start()
    }

    override fun pause() {
        mp.pause()
    }

    override fun release() {
        runCatching { mp.release() }
    }
}

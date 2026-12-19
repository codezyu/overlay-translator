package app.interpreter.bili

// 可替换的播放器抽象：便于用假播放器在 JVM 单测里记录调用；真实实现由 Narrator 里的 MediaPlayer 适配器提供。
interface LineAudioPlayer {
    fun setDataSource(path: String)
    fun prepareAsync()
    fun setGain(value: Float)
    fun duration(): Int
    fun currentPosition(): Int
    fun isPlaying(): Boolean

    // 首次开口：写入一次固定的非零语速和 1.0 音调；对已准备好的 MediaPlayer，这等同于开始播放。
    fun startWithSpeed(speed: Float)

    // 从暂停恢复：只调用一次 start()，不再写播放参数。
    fun resume()
    fun pause()
    fun release()
}

interface LinePlaybackCallback {
    fun onPrepared(player: LineAudioPlayer)
    fun onCompletion(player: LineAudioPlayer)
    fun onError(player: LineAudioPlayer)
}

// 单句朗读的显式状态机（纯 Kotlin，无 Android 依赖）。
// 空闲 -> 准备中 -> 待播 -> 朗读中 <-> 已暂停；完成/失败/重置都回空闲。
// 每句的语速在首次获准开口时计算一次并锁定，整句不再变化。
class LinePlayback(
    private val createPlayer: (LinePlaybackCallback) -> LineAudioPlayer,
    private val onEnd: (line: Int, failed: Boolean) -> Unit,
    private val onStartSpeaking: (line: Int) -> Unit = {},
) : LinePlaybackCallback {
    enum class State { IDLE, PREPARING, READY, SPEAKING, PAUSED }

    var state: State = State.IDLE
        private set
    var line: Int = -1
        private set
    var speed: Float = 0f
        private set

    private var player: LineAudioPlayer? = null
    private var gain = 1f
    fun setGain(value: Float) {
        gain = value.coerceIn(0f,1f)
        if (state == State.SPEAKING) runCatching { player?.setGain(gain) }
    }

    private var allowed = false
    private var lastDue = false
    private var lastNow = 0L
    private var lastRate = 1.0
    private var lastQueue: SpeechQueue? = null

    // 每次视频进度 tick 调用：记录最新许可、字幕时间点、视频进度和倍速；只在合法时机触发状态转换。
    fun sync(index: Int, path: String?, allowed: Boolean, due: Boolean,
             nowMs: Long, rate: Double, queue: SpeechQueue) {
        this.allowed = allowed
        if (state == State.IDLE) {
            lastDue = due
            lastNow = nowMs
            lastRate = rate
            lastQueue = queue
            if (allowed && due && path != null) bind(index, path)
            return
        }
        if (index != line) return
        lastDue = due
        lastNow = nowMs
        lastRate = rate
        lastQueue = queue
        if (!allowed) {
            if (state == State.SPEAKING) pauseInternal()
            return
        }
        when (state) {
            State.PREPARING -> Unit
            State.READY -> if (due) startSpeaking()
            State.SPEAKING -> Unit // 重复同步或暂时 isPlaying==false 都不重启，等待明确事件
            State.PAUSED -> if (due) resumeSpeaking()
            State.IDLE -> Unit
        }
    }

    // 明确暂停：撤销播放许可；朗读中且仍在播放才 pause()，否则等待完成回调。
    fun pause() {
        allowed = false
        if (state == State.SPEAKING) pauseInternal()
    }

    // 解除当前句：跳转、换片、重置或关闭时调用，不推进旧队列。
    fun clear() {
        val old = player
        player = null
        state = State.IDLE
        line = -1
        speed = 0f
        allowed = false
        lastDue = false
        lastNow = 0L
        lastRate = 1.0
        lastQueue = null
        if (old != null) runCatching { old.release() }
    }

    // 保留旧的实时延迟测量语义；返回 null 表示空闲（由调用方按 ready 状态回退计算）。
    fun lag(nowMs: Long, queue: SpeechQueue): Long? {
        return when (state) {
            State.IDLE -> null
            State.PREPARING, State.READY -> queue.lag(nowMs, 0, 0)
            State.SPEAKING, State.PAUSED -> {
                val p = player ?: return queue.lag(nowMs, 0, 0)
                val duration = p.duration()
                if (duration > 0) queue.lag(nowMs, p.currentPosition(), duration)
                else queue.lag(nowMs, 0, 0)
            }
        }
    }

    private fun bind(index: Int, path: String) {
        val p = try { createPlayer(this) } catch (_: Exception) {
            onEnd(index,true)
            return
        }
        player = p
        line = index
        speed = 0f
        state = State.PREPARING
        try {
            p.setDataSource(path)
            p.prepareAsync()
        } catch (_: Exception) {
            finishCurrent(failed = true)
        }
    }

    private fun startSpeaking() {
        if (state != State.READY) return
        val p = player ?: return
        val q = lastQueue ?: return
        val duration = p.duration()
        val lag = q.lag(lastNow, 0, duration)
        val fixed = q.speed(duration, lastRate, lag)
        if (q.plannedLines > 0) android.util.Log.d("VoicePace","lines=${q.plannedLines} duration=$duration lag=$lag speed=$fixed")
        try {
            p.setGain(gain)
            p.startWithSpeed(fixed)
        } catch (_: Exception) {
            finishCurrent(failed = true)
            return
        }
        speed = fixed
        state = State.SPEAKING
        onStartSpeaking(line)
    }

    private fun resumeSpeaking() {
        if (state != State.PAUSED) return
        val p = player ?: return
        try {
            p.setGain(gain)
            p.resume()
        } catch (_: Exception) {
            finishCurrent(failed = true)
            return
        }
        state = State.SPEAKING
        onStartSpeaking(line)
    }

    private fun pauseInternal() {
        val p = player ?: return
        try {
            if (p.isPlaying()) {
                p.pause()
                state = State.PAUSED
            }
        } catch (_: Exception) {
            finishCurrent(failed = true)
        }
    }

    override fun onPrepared(player: LineAudioPlayer) {
        if (player !== this.player || state != State.PREPARING) return
        state = State.READY
        if (allowed && lastDue) startSpeaking()
    }

    override fun onCompletion(player: LineAudioPlayer) {
        if (player !== this.player) return
        finishCurrent(failed = false)
    }

    override fun onError(player: LineAudioPlayer) {
        if (player !== this.player) return
        finishCurrent(failed = true)
    }

    // 完成和失败共用收尾：先清空当前实例引用，再释放资源；同一实例的迟到/重复回调被身份检查拦下。
    private fun finishCurrent(failed: Boolean) {
        val p = player ?: return
        val idx = line
        player = null
        state = State.IDLE
        line = -1
        speed = 0f
        allowed = false
        lastDue = false
        lastNow = 0L
        lastRate = 1.0
        lastQueue = null
        runCatching { p.release() }
        if (idx >= 0) onEnd(idx, failed)
    }
}

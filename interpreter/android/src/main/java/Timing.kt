package app.interpreter.bili

fun chineseRank(code: String): Int? = when (val lang = code.lowercase()) {
    "zh-cn", "zh-hans", "zh" -> 0
    "zh-hant", "zh-tw", "zh-hk" -> 1
    "ai-zh", "ai-zh-cn", "ai-zh-hans" -> 3
    else -> if (lang.startsWith("zh-")) 2 else null
}

// Caption times decide when a line may start. Only completion advances the queue.
class SpeechQueue(private var bounds: LongArray, active: Int, position: Long) {
    var next = if (active >= 0) active else 0
        private set

    init {
        while (next < bounds.size / 2 && bounds[next*2+1] <= position) next++
    }

    fun extend(updated: LongArray) {
        require(updated.size >= bounds.size && bounds.indices.all { updated[it] == bounds[it] })
        bounds = updated
    }

    fun due(now: Long) = next < bounds.size / 2 && bounds[next*2] <= now

    private var groupEnd = next
    private var reading = Reading()

    private var batch = emptyList<VoiceTiming>()
    val plannedLines get() = batch.size
    private var lastFactor: Double? = null
    fun prepare(end: Int, hint: Reading, personal: List<VoiceTiming> = emptyList()) {
        batch = personal
        require(end in next until bounds.size/2)
        groupEnd = end
        reading = hint
    }

    fun advance() {
        if (next < bounds.size / 2) next = groupEnd + 1
        groupEnd = next
        reading = Reading()
        batch = emptyList()
    }

    // Count only the current utterance. Prefetching a later line cannot stall the clock.
    fun waitingLag(now: Long, ready: Boolean, synthesizing: Boolean): Long =
        if (ready || synthesizing) lag(now,0,0) else 0L

    // Measure the spoken fraction in video time, not the age of the first word.
    fun lag(now: Long, position: Int, duration: Int): Long {
        if (!due(now)) return 0L
        val start = bounds[2*next]
        val span = bounds[2*groupEnd+1] - start
        val fraction = if (duration > 0) (position.toDouble()/duration).coerceIn(0.0,1.0) else 0.0
        return (now-start-(span*fraction).toLong()).coerceAtLeast(0)
    }

    fun speed(duration: Int, rate: Double, lag: Long = 0): Float {
        if (batch.isNotEmpty()) {
            val target = batchFactor(batch,bounds[next*2],lag,reading.speed)
            val previous = lastFactor?.takeIf { next > 0 && bounds[next*2]-bounds[next*2-1] <= 1200 }
            val factor = if (previous == null) target else target.coerceIn(previous-0.035,previous+0.035)
            lastFactor = factor
            return (factor*rate).coerceIn(0.5,2.0).toFloat()
        }
        lastFactor = null
        val end = bounds[groupEnd*2+1]
        val window = (end - bounds[next*2]).coerceAtLeast(1)
        // Reserve space *inside* the original time slot. Never delay the next cue
        // or add another pause when the source already contains enough silence.
        val nextStart = bounds.getOrNull(groupEnd*2+2)
        val gap = if (nextStart == null) reading.pause.toLong() else (nextStart-end).coerceAtLeast(0)
        val reserve = (reading.pause-gap).coerceIn(0L,window/3)
        val base = (duration.toDouble() / window).coerceIn(1.0, 1.15)
        val suggested = base * reading.speed.coerceIn(0.85,1.15)
        val paced = if (reserve > 0 || reading.speed < 1.0)
            maxOf(suggested, duration.toDouble() / (window-reserve)) else suggested
        val catchUp = ((lag - 250) / 1750.0).coerceIn(0.0, 1.0)
        val target = paced.coerceAtMost(1.35) * (1.0-catchUp) + 1.35 * catchUp
        return (target * rate).coerceIn(0.5, 2.0).toFloat()
    }
}

// Limit changes to 0.2x per second across both ticks and sentence boundaries.
class VoicePace {
    private var previous = 1f
    private var lastTick: Long? = null

    fun approach(target: Float, nowMs: Long): Float {
        val elapsed = lastTick?.let { (nowMs-it).coerceIn(0, 250) } ?: 0L
        lastTick = nowMs
        val step = elapsed * 0.0002f
        previous = target.coerceIn(previous-step,previous+step)
        return previous
    }
}

// 字幕滚动面板只渲染当前朗读行附近的一段，返回包含该行的半开区间 [first, last)。
fun subtitleWindow(focus: Int, count: Int, half: Int = 10): IntRange {
    if (count <= 0) return IntRange.EMPTY
    val size = 2 * half + 1
    val center = if (focus in 0 until count) focus else 0
    val first = (center - half).coerceIn(0, maxOf(0, count - size))
    val last = minOf(count, first + size)
    return first until last
}

enum class VideoAction { HOLD, RESUME, NONE }

class CatchUp {
    var holding = false
        private set

    fun cancel() { holding = false }

    fun update(lag: Long, running: Boolean, pausedByUs: Boolean): VideoAction {
        if (holding && !pausedByUs) {
            cancel()
            return VideoAction.NONE
        }
        if (!holding && running && lag > 2000) {
            holding = true
            return VideoAction.HOLD
        }
        if (holding && lag <= 500) {
            cancel()
            return VideoAction.RESUME
        }
        return VideoAction.NONE
    }
}

fun isPlayerPage(url: String?): Boolean {
    val page = url?.substringBefore('?')?.substringBefore('#')
    return page == "https://player.bilibili.com/player.html" ||
        page == "https://www.bilibili.com/blackboard/webplayer/mbplayer.html"
}

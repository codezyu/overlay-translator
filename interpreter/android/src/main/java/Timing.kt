package app.interpreter.bili

fun chineseRank(code: String): Int? = when (val lang = code.lowercase()) {
    "zh-cn", "zh-hans", "zh" -> 0
    "zh-hant", "zh-tw", "zh-hk" -> 1
    "ai-zh", "ai-zh-cn", "ai-zh-hans" -> 3
    else -> if (lang.startsWith("zh-")) 2 else null
}

// Caption times decide when a line may start. Only completion advances the queue.
class SpeechQueue(private val bounds: LongArray, active: Int, position: Long) {
    var next = if (active >= 0) active else 0
        private set

    init {
        while (next < bounds.size / 2 && bounds[next*2+1] <= position) next++
    }

    fun due(now: Long) = next < bounds.size / 2 && bounds[next*2] <= now

    fun advance() {
        if (next < bounds.size / 2) next++
    }

    // Measure the spoken fraction in video time, not the age of the first word.
    fun lag(now: Long, position: Int, duration: Int): Long {
        if (!due(now)) return 0L
        val start = bounds[2*next]
        val span = bounds[2*next+1] - start
        val fraction = if (duration > 0) (position.toDouble()/duration).coerceIn(0.0,1.0) else 0.0
        return (now-start-(span*fraction).toLong()).coerceAtLeast(0)
    }

    fun speed(duration: Int, rate: Double, lag: Long = 0): Float {
        val window = (bounds[next*2+1] - bounds[next*2]).coerceAtLeast(1)
        val base = (duration.toDouble() / window).coerceIn(1.0, 1.15)
        val catchUp = ((lag - 250) / 1750.0).coerceIn(0.0, 1.0)
        val target = base + (1.35 - base) * catchUp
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

package app.interpreter.bili

const val FAST_SLOT = 30_000L

fun DubbingOptions.slotMs(embeddedChinese: Boolean) =
    if (service == TextService.GO && !embeddedChinese) FAST_SLOT else WINDOW_MS

// Costs are wall milliseconds per millisecond of source media.
internal class BatchPacer {
    private var translation = 0.0
    @Volatile private var recognition = 0.0
    private fun average(old: Double, sample: Double) =
        if (old == 0.0) sample else 0.65 * old + 0.35 * sample

    fun measure(media: Long, elapsed: Long, asr: Boolean = false) {
        if (media <= 0 || elapsed <= 0) return
        val ratio = elapsed.toDouble() / media
        if (asr) recognition = average(recognition,ratio) else translation = average(translation,ratio)
    }

    fun target(buffer: Long, paused: Boolean, speed: Double, ttsCost: Double): Long {
        if (paused && buffer > 0) return 300_000L
        if (buffer < FAST_SLOT) return FAST_SLOT
        val reserve = buffer / speed.coerceIn(0.25,4.0)
        val tier = when {
            reserve < 60_000 -> 60_000L
            reserve < 180_000 -> 120_000L
            reserve < 300_000 -> 300_000L
            else -> 600_000L
        }
        if (translation == 0.0) return tier
        // Stages overlap. Limit throughput by the slowest measured stage.
        val cost = maxOf(translation,recognition,ttsCost.coerceAtLeast(0.0))
        val cap = if (reserve >= 300_000) 600_000L else if (reserve >= 90_000) 300_000L else tier
        return listOf(600_000L,300_000L,120_000L,60_000L).firstOrNull {
            it <= cap && it * cost <= reserve * 0.75
        } ?: FAST_SLOT
    }
}

internal fun firstGap(done: BooleanArray, index: Int): Int {
    var i = index
    while (i < done.size && done[i]) i++
    return i
}

internal fun contiguousEnd(done: BooleanArray, held: Map<Int,Long>, slot: Long, now: Long, duration: Long): Long {
    val gap = firstGap(done,(now / slot).toInt().coerceIn(done.indices))
    return minOf(gap * slot,held[gap-1] ?: duration,duration).coerceAtLeast(now)
}

internal class InvalidTranslation(cause: Exception) : IllegalStateException("译文格式异常",cause)

// Split only failures that a smaller request can resolve. Never fan out authentication or quota errors.
internal fun <T> retryHalves(count: Int, cancelled: () -> Boolean, retry: (Int) -> Unit,
                             send: (Int,Int) -> List<T>): List<T> {
    fun part(start: Int, end: Int, depth: Int): List<T> {
        if (cancelled()) throw TaskCancelled()
        try {
            val rows = send(start,end)
            if (rows.size != end-start) throw InvalidTranslation(IllegalArgumentException())
            return rows
        } catch (e: Exception) {
            if (cancelled()) throw TaskCancelled()
            if (e !is InvalidTranslation && e !is java.net.SocketTimeoutException &&
                e !is java.io.EOFException && e !is org.json.JSONException) throw e
            if (depth >= 4 || end-start <= 1) throw e
            val mid = (start+end)/2
            retry(end-start)
            return part(start,mid,depth+1) + part(mid,end,depth+1)
        }
    }
    return if (count == 0) emptyList() else part(0,count,0)
}

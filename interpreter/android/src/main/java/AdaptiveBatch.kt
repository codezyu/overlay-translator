package app.interpreter.bili

const val FAST_SLOT = 30_000L

fun DubbingOptions.slotMs(embeddedChinese: Boolean) =
    if (service == TextService.GO && !embeddedChinese) FAST_SLOT else WINDOW_MS

// Costs are wall milliseconds per millisecond of source media.
internal class BatchPacer {
    private var translation = 0.0
    private var retryLimit = MAX_BATCH
    @Volatile private var recognition = 0.0
    private fun average(old: Double, sample: Double) =
        if (old == 0.0) sample else 0.65 * old + 0.35 * sample

    fun measure(media: Long, elapsed: Long, asr: Boolean = false) {
        if (media <= 0 || elapsed <= 0) return
        val ratio = elapsed.toDouble() / media
        if (asr) recognition = average(recognition,ratio) else translation = average(translation,ratio)
    }

    // A failed five-minute request must not be followed by the same five-minute
    // request shifted by one slot. Grow again only after a successful batch.
    fun completed(requested: Long, delivered: Long, elapsed: Long, retried: Boolean) {
        measure(delivered,elapsed)
        if (retried) retryLimit = minOf(retryLimit, SIZES.firstOrNull { it <= requested/2 } ?: FAST_SLOT)
        else if (delivered >= retryLimit)
            retryLimit = SIZES.lastOrNull { it > retryLimit } ?: MAX_BATCH
    }

    fun target(buffer: Long, paused: Boolean, speed: Double, ttsCost: Double,
               waitAll: Boolean = false): Long {
        if (waitAll && buffer > 0) return minOf(300_000L,retryLimit)
        // A paused player can resume at any time. In particular, a single
        // translated slot with an unfinished sentence is not a safe reserve.
        val reserve = buffer / speed.coerceIn(0.25,4.0)
        if (buffer < FAST_SLOT || reserve < FAST_SLOT) return FAST_SLOT
        val tier = when {
            paused && reserve >= 90_000 -> 300_000L
            reserve < 60_000 -> 60_000L
            reserve < 180_000 -> 120_000L
            reserve < 300_000 -> 300_000L
            else -> 600_000L
        }
        if (translation == 0.0) return minOf(tier,retryLimit)
        // Stages overlap. Limit throughput by the slowest measured stage.
        val cost = maxOf(translation,recognition,ttsCost.coerceAtLeast(0.0))
        val cap = if (reserve >= 300_000) 600_000L else if (reserve >= 90_000) 300_000L else tier
        return SIZES.firstOrNull {
            it <= cap && it <= retryLimit && it * cost <= reserve * 0.75
        } ?: FAST_SLOT
    }

    private companion object {
        const val MAX_BATCH = 600_000L
        val SIZES = longArrayOf(MAX_BATCH,300_000L,120_000L,60_000L,FAST_SLOT)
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

package app.interpreter.bili

/**
 * The reserve ends at the first gap, even if many later files are cached.
 * Fast attack / slow release keeps an expensive utterance in the estimate.
 */
class PlaybackBudget {
    @Volatile var spare = false
        private set
    @Volatile var tight = true
        private set
    @Volatile var buffering = false
        private set

    // Four nearby utterances keep priority. Beyond them, keep roughly half a
    // minute warm and expand for slow synthesis / fast playback, never to hours.
    fun horizon(speed: Double): Long {
        val target = (speechMs*6 + extractionMs + 1_500L).coerceIn(30_000L,90_000L)
        return (target*speed.coerceIn(0.5,2.0)).toLong()
    }

    private var speechMs = 2_500L
    @Volatile private var extractionMs = 6_500L
    private var settledAt: Long? = null

    private fun estimate(old: Long, sample: Long): Long =
        maxOf(sample,(old*4 + sample)/5).coerceIn(250,90_000)

    fun measuredSpeech(ms: Long) { speechMs = estimate(speechMs,ms) }
    fun measuredExtraction(ms: Long) { extractionMs = estimate(extractionMs,ms) }

    fun reset() {
        tight = true
        buffering = false
        spare = false
        settledAt = null
    }

    // Only the UI clock writes the scheduling state. Delay opening the gate but
    // close it immediately on a stall, a seek, or a shrinking reserve.
    fun update(now: Long, remainingMs: Long, speed: Double, playing: Boolean, videoBusy: Boolean) {
        buffering = videoBusy
        val reserve = remainingMs.coerceAtLeast(0L)/speed.coerceIn(0.25,4.0)
        tight = videoBusy || playing && reserve < speechMs+1_000L
        val needed = speechMs+extractionMs+1_500L
        if (videoBusy || playing && reserve < needed) {
            spare = false
            settledAt = null
        } else {
            if (settledAt == null) settledAt = now
            spare = now - (settledAt ?: now) >= 1_500L
        }
    }
}

internal fun continuousAudioEnd(bounds: LongArray, cursor: Int, ready: Set<Int>, ends: Map<Int,Int>): Long? {
    var i = cursor
    while (i in ready) i = (ends[i] ?: i) + 1
    return bounds.getOrNull(2*i) ?: bounds.lastOrNull()
}

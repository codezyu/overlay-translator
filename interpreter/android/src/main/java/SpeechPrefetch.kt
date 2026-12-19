package app.interpreter.bili

// Prioritize imminent audio, respect the existing cloud request ceiling and
// avoid polling the filesystem on every playback tick when the cache is full.
internal class SpeechPrefetch(private val nowMs: () -> Long, private val freeBytes: () -> Long) {
    private var checkedAt: Long? = null
    private var spaceAvailable = false

    fun next(
        bounds: LongArray, cursor: Int, ready: Set<Int>, failed: Set<Int>, ends: Map<Int,Int>,
        position: Long, playing: Boolean, videoUnderLoad: Boolean,
        horizonMs: Long = 30_000L, cloud: (Int) -> Boolean
    ): Int? {
        var candidate = cursor
        var steps = 0
        while (candidate in ready || candidate in failed) {
            if (++steps >= 160) return null
            candidate = (ends[candidate] ?: candidate) + 1
        }
        if (candidate !in 0 until bounds.size / 2) return null
        if (cloud(candidate) && (!playing || steps >= 4)) return null
        if (steps < 4) return candidate
        val horizon = if (videoUnderLoad) minOf(horizonMs,18_000L) else horizonMs
        if (bounds[candidate*2] - position > horizon) return null
        val time = nowMs()
        val last = checkedAt
        if (last == null || time - last >= 1000) {
            checkedAt = time
            spaceAvailable = freeBytes() >= 100_000_000L
        }
        return candidate.takeIf { spaceAvailable }
    }
}

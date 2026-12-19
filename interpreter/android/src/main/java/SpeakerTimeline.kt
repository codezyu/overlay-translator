package app.interpreter.bili

// Owned by one video session. AI hints, user corrections and changes to the
// selected voice never modify the acoustic data or require another match.
internal class SpeakerTimeline(maxSpeakers: Int) {
    private val registry = SpeakerRegistry(maxSpeakers = maxSpeakers)
    private val turns = mutableListOf<Turn>()
    private var covered = emptyList<LongArray>()
    private var cachedBounds: LongArray? = null
    private var cachedEnded = false
    private var cachedIds = IntArray(0)

    fun commit(window: AnalysisWindow, speakers: List<WindowSpeaker>): Map<Int, Int> {
        val mapping = registry.assign(speakers)
        for (speaker in speakers) {
            val id = mapping[speaker.localId] ?: continue
            if (id < 0) continue
            for (segment in speaker.segments) {
                val start = maxOf(segment.startMs, window.retainedStartMs)
                val end = minOf(segment.endMs, window.retainedEndMs)
                if (end > start) turns.add(Turn(start, end, id))
            }
        }
        covered = mergeIntervals(covered + listOf(longArrayOf(window.retainedStartMs, window.retainedEndMs)))
        cachedBounds = null
        return mapping
    }

    fun assign(bounds: LongArray, ended: Boolean): IntArray {
        if (cachedEnded != ended || cachedBounds?.contentEquals(bounds) != true) {
            // Merged disjoint intervals are already sorted. A continuous cue
            // must fit entirely in one of them, even after a seek.
            cachedIds = SpeakerMatcher.assign(bounds, turns) { start, end ->
                ended || covered.any { it[0] <= start && it[1] >= end }
            }
            cachedBounds = bounds.copyOf()
            cachedEnded = ended
        }
        return cachedIds.copyOf()
    }
}

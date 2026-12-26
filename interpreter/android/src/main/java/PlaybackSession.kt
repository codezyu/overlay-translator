package app.interpreter.bili

// Only the main looper touches clock ownership, player commands and catch-up.
// Worker results carry their own clip/seek versions and never advance the clock.
internal class PlaybackSession {
    val state = BackgroundSession()
    val catchUp = CatchUp()
    private var nativeClock = false
    private var version = 0L
    private var query: Long? = null
    private var requestedAt = 0L
    private var lastVolume = Double.NaN
    private var lastResume = Double.NaN
    private var cachedPoll = ""

    fun playerScript(command: String, volume: Double, resume: Double): String {
        if (command.isNotEmpty()) return PlayerScript.build(command,volume,resume)
        if (volume != lastVolume || resume != lastResume) {
            cachedPoll = PlayerScript.build("",volume,resume)
            lastVolume = volume
            lastResume = resume
        }
        return cachedPoll
    }

    fun invalidate() {
        version++
        query = null
    }

    fun cancelHold() {
        invalidate()
        catchUp.cancel()
    }

    fun useNativeClock(active: Boolean) {
        if (active == nativeClock) return
        nativeClock = active
        cancelHold()
    }

    fun reset() {
        nativeClock = false
        cancelHold()
        state.reset()
    }

    // A missing WebView callback (navigation, renderer restart) must not lock out
    // all later polls. An old callback must never clear a newer poll.
    fun beginPoll(now: Long): Long? {
        if (nativeClock || query != null && now - requestedAt < 1_000L) return null
        requestedAt = now
        val token = ++version
        query = token
        return token
    }

    fun accept(token: Long): Boolean {
        if (nativeClock || query != token) return false
        query = null
        return true
    }

    /** The selected clock is the sole owner of the cursor and lag decision. */
    fun synchronize(t: Track, time: Long, duration: Long, rate: Double, seek: Int, ended: Boolean,
                    enabled: Boolean, running: Boolean, held: Boolean, voices: Narrator,
                    speakers: MultiSpeakerEngine): SyncResult {
        val line = activeLine(t.bounds,time)
        if (enabled) voices.sync(t,line,time,running || held,seek,rate,ended)
        speakers.onTick(time,duration,seek,ended,enabled)
        val action = if (enabled) catchUp.update(voices.lag(),running,held) else VideoAction.NONE
        if (action != VideoAction.NONE) invalidate()
        return SyncResult(line,action)
    }

    class SyncResult(val line: Int, val action: VideoAction)

    fun scriptReady(script: ScriptTimeline?, ms: Long, waitAll: Boolean, allowOriginal: Boolean,
                    hasTrack: Boolean = true): Boolean =
        if (script == null) hasTrack || allowOriginal
        else script.ready(ms) && (!waitAll || script.complete || allowOriginal)
}

// Same half-open intervals as core::active. A tick never copies the entire timeline across JNI.
internal fun activeLine(bounds: LongArray, time: Long): Int {
    var low = 0
    var high = bounds.size / 2
    while (low < high) {
        val mid = (low + high) ushr 1
        if (bounds[mid*2] <= time) low = mid+1 else high = mid
    }
    return if (low > 0 && time < bounds[low*2-1]) low-1 else -1
}

internal fun Reading.sameBoundary(other: Reading) = join == other.join && openEnd == other.openEnd &&
    continues == other.continues && internalBreak == other.internalBreak

// Compare the unmodified text. Applying pronunciation rules to a full book on
// every append is expensive and timing-only refinements must not restart speech.
internal fun Track.acceptsExtension(next: Track): Boolean {
    if (next.lines.size < lines.size || next.bounds.size < bounds.size) return false
    if (embeddedChinese && next.embeddedChinese && bounds.contentEquals(next.bounds)) return true
    for (i in lines.indices) {
        if (lines[i] != next.lines[i] || speech.getOrNull(i) != next.speech.getOrNull(i) ||
            bounds[i*2] != next.bounds[i*2] || bounds[i*2+1] != next.bounds[i*2+1]) return false
        val a = readings.getOrNull(i)
        val b = next.readings.getOrNull(i)
        if (a != b && (a == null || b == null || !a.sameBoundary(b))) return false
    }
    return true
}

package app.interpreter.bili

internal data class ScriptBudget(val mediaMs: Long, val reserve: Long, val usesAudio: Boolean,
                                 val requests: Int = 1)

// Policy only: no worker threads, model instances, files or UI dependencies.
// Playback publishes measurements. Script and speaker workers read snapshots.
class ResourceScheduler {
    companion object {
        const val MAX_JOBS = 2
        // Four short requests are at most two minutes of speculative text.
        // Their memory and network budget is independent from voice synthesis.
        const val MAX_GO_REQUESTS = 4
        // There is one system synthesizer and one billable network slot.
        // Personal voices can overlap cache work while sharing GPU admission.
        fun accepts(voice: RoleVoice, running: Collection<RoleVoice>): Boolean = when {
            running.size >= MAX_JOBS -> false
            voice.packId.isEmpty() -> running.none { it.packId.isEmpty() }
            CloudProvider.from(voice.packId) != null -> running.none { CloudProvider.from(it.packId) != null }
            else -> true
        }
    }

    @Volatile var spare = false
        private set
    @Volatile var tight = true
        private set
    @Volatile var buffering = false
        private set
    @Volatile private var preparedUntil: Long? = null
    @Volatile private var synthesisCost = 0.0
    @Volatile private var constrained = false
    private var recoverAt = 0L
    private var reserveMs = 0.0

    fun memoryPressure(now: Long) {
        recoverAt = now + (2*speechMs + extractionMs).coerceIn(10_000L,30_000L)
        constrained = true
        pause()
    }

    fun shouldWarm(packId: String?) = !constrained && packId?.startsWith("personal-") == true

    internal val memoryLimited get() = constrained
    internal fun readyMs(position: Long): Long? = preparedUntil?.let { (it-position).coerceAtLeast(0L) }

    // Let a second sentence overlap while filling the buffer. Once the next
    // several sentences are safe, one job suffices to maintain the reserve.
    fun canSynthesize(inFlight: Int, playing: Boolean, videoBusy: Boolean): Boolean =
        inFlight == 0 || (inFlight < MAX_JOBS && playing && !videoBusy && !constrained &&
            reserveMs < (speechMs*3 + 1_500).coerceIn(10_000L,30_000L))

    internal fun scriptBudget(pacer: BatchPacer, now: Long, scriptEnd: Long, paused: Boolean,
                              speed: Double, voice: Boolean, waitAll: Boolean): ScriptBudget {
        // Once there is both a healthy audio cushion and a longer contiguous
        // script, don't cap text batches at the much smaller WAV prefetch depth.
        val sound = preparedUntil.takeIf { voice && !waitAll && !paused }?.takeUnless {
            val rate = speed.coerceIn(0.25,4.0)
            (it-now)/rate >= FAST_SLOT/2 && (scriptEnd-now)/rate >= FAST_SLOT*3
        }
        val reserve = (minOf(scriptEnd,sound ?: scriptEnd)-now).coerceAtLeast(0)
        val duration = if (constrained || buffering && !waitAll) FAST_SLOT
            else pacer.target(reserve,paused,speed,if (voice) synthesisCost else 0.0,waitAll)
        val requests = if (duration > FAST_SLOT || waitAll || !allowMoreText(scriptEnd-now,speed,paused,voice)) 1
            else pacer.parallelism((scriptEnd-now).coerceAtLeast(0),speed)
        return ScriptBudget(duration,reserve,sound != null,requests)
    }

    fun recognitionAhead(windows: Int) = if (constrained || buffering) 1 else (windows*2).coerceIn(1,10)

    internal fun yieldQuestionAudio() = buffering || constrained

    internal fun allowMoreText(reserve: Long, speed: Double, paused: Boolean, voice: Boolean) =
        !constrained && !buffering && !paused && voice && reserve/speed.coerceIn(0.25,4.0) < FAST_SLOT*2

    // Even the first slow response may warrant another independent window.
    // Use the same 25% headroom as the sustained throughput calculation.
    internal fun expansionDelay(lanes: Int, elapsed: Long, speed: Double): Long? {
        if (lanes !in 1 until MAX_GO_REQUESTS || constrained || buffering) return null
        return (lanes*FAST_SLOT*0.75/speed.coerceIn(0.25,4.0)).toLong().minus(elapsed).coerceAtLeast(1)
    }

    fun playback(now: Long, position: Long, end: Long?, speed: Double, playing: Boolean, videoBusy: Boolean) {
        preparedUntil = end
        update(now,(end ?: position)-position,speed,playing,videoBusy)
    }

    // Four nearby utterances keep priority. Beyond them, keep roughly half a
    // minute warm and expand for slow synthesis / fast playback, never to hours.
    fun horizon(speed: Double): Long {
        if (constrained) return 0L
        val target = (speechMs*6 + extractionMs + 1_500L).coerceIn(30_000L,90_000L)
        return (target*speed.coerceIn(0.5,2.0)).toLong()
    }

    private var speechMs = 2_500L
    @Volatile private var extractionMs = 6_500L
    private var settledAt: Long? = null

    private fun estimate(old: Long, sample: Long): Long =
        maxOf(sample,(old*4 + sample)/5).coerceIn(250,90_000)

    fun measuredSpeech(ms: Long, media: Long = 0L) {
        speechMs = estimate(speechMs,ms)
        if (media > 0) {
            val ratio = ms.toDouble()/media
            synthesisCost = if (synthesisCost == 0.0) ratio else synthesisCost*0.8+ratio*0.2
        }
    }
    fun measuredExtraction(ms: Long) { extractionMs = estimate(extractionMs,ms) }

    fun reset() {
        preparedUntil = null
        synthesisCost = 0.0
        pause()
    }

    fun pause() {
        reserveMs = 0.0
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
        reserveMs = reserve
        constrained = now < recoverAt
        tight = constrained || videoBusy || playing && reserve < speechMs+1_000L
        val needed = speechMs+extractionMs+1_500L
        if (constrained || videoBusy || playing && reserve < needed) {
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

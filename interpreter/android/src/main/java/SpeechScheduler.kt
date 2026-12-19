package app.interpreter.bili

import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RejectedExecutionException

/** Only read-only data crosses to the file/decision queue. */
internal class SpeechDemand(
    val track: Track, val cursor: Int, val ready: Set<Int>, val failures: Set<Int>,
    val ends: Map<Int,Int>, val position: Long, val playing: Boolean, val busy: Boolean,
    val speakers: IntArray?, val voices: Map<Int,RoleVoice>, val fallback: RoleVoice, val horizon: Long = 30_000L,
    val pending: Map<Int,RoleVoice> = emptyMap()
) {
    fun voice(i: Int) = speakers?.getOrNull(i)?.let { voices[it] } ?: fallback
}

internal class SpeechPlan(val index: Int, val end: Int, val voice: RoleVoice, val line: String, val file: File?)

// One in-flight decision. No timer, no worker blocked waiting for the playback clock.
internal class SpeechScheduler(
    private val cache: File, private val worker: Executor,
    private val post: (Runnable) -> Unit, private val clock: () -> Long
) {
    private val prefetch = SpeechPrefetch(clock) { cache.usableSpace }
    @Volatile private var version = 0L
    private var planning = false
    private var nextCheck = 0L

    fun invalidate() {
        version++
        nextCheck = 0L
    }

    fun available() = !planning && clock() >= nextCheck

    fun submit(demand: SpeechDemand, accept: (SpeechPlan)->Unit) {
        check(!planning)
        planning = true
        val token = version
        worker.execute {
            val result = if (version != token) null else runCatching { plan(demand) }.getOrNull()
            post(Runnable {
                planning = false
                if (version != token) discard(result?.file)
                else if (result == null) nextCheck = clock()+1_000
                else accept(result)
            })
        }
    }

    private fun plan(d: SpeechDemand): SpeechPlan? {
        val t = d.track
        // Skip work already dispatched, but never include it in the playable reserve.
        val i = prefetch.next(t.bounds,d.cursor,d.ready+d.pending.keys,d.failures,d.ends,d.position,
            d.playing,d.busy,d.horizon) { CloudProvider.from(d.voice(it).packId) != null } ?: return null
        // Paused playback can warm the current local sentence, never empty a full queue of work.
        if (!d.playing && i != d.cursor) return null
        val selected = d.voice(i)
        if (!ResourceScheduler.accepts(selected,d.pending.values)) return null
        val end = t.sentenceEnd(i,d.speakers)
        val cloud = CloudProvider.from(selected.packId) != null
        val line = (i..end).joinToString("") {
            if (cloud) percentReading(medicalReading(t.lines[it])) else t.spoken(it)
        }
        return SpeechPlan(i,end,selected,line,scratch())
    }

    fun scratch(): File? = runCatching { File.createTempFile("voice-", ".wav",cache) }.getOrNull()

    fun discard(file: File?) = discardSpeechFile(worker,file)
}

internal fun discardSpeechFile(worker: Executor, file: File?) {
    if (file == null) return
    val cleanup = Runnable { file.delete() }
    try { worker.execute(cleanup) }
    catch (_: RejectedExecutionException) {
        // A stale callback may arrive after Activity teardown.
        ForkJoinPool.commonPool().execute(cleanup)
    }
}

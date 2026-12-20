package app.interpreter.bili

import android.content.Context
import java.io.Closeable
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal fun asrIdentity(mode: Recognition) = "asr-v1-$mode"

internal fun scriptFolder(files: File, clip: Clip, duration: Long, identity: String) =
    File(files,"dubbing/${clip.id}-${clip.cid}/" + digestKey("$duration:$identity"))

// Old installations have one-minute "m" windows. Go has also written "h"
// half-minutes for several releases. Only join two complete halves.
internal fun sourceWindow(i: Int, slot: Long, duration: Long, read: (String) -> List<Cue>?): List<Cue>? {
    if (i < 0 || i*slot >= duration) return null
    if (slot == FAST_SLOT) return read("h$i") ?: read("m${i/2}")?.filter { it.start/slot == i.toLong() }
    require(slot == WINDOW_MS)
    read("m$i")?.let { return it }
    val first = read("h${i*2}") ?: return null
    if (i*slot+FAST_SLOT >= duration) return first
    return first + (read("h${i*2+1}") ?: return null)
}

// Only identical work should wait across tabs. A hash collision must not put
// a different video behind a multi-minute download. Drop idle gates promptly.
internal class MediaWorkLocks<K : Any> {
    private class Gate {
        val lock = ReentrantLock(true)
        var users = 0
    }
    private val active = mutableMapOf<K,Gate>()
    fun <T> run(key: K, cancelled: () -> Boolean, block: () -> T): T {
        val gate = synchronized(active) { active.getOrPut(key,::Gate).also { it.users++ } }
        try {
            while (!cancelled()) {
                val acquired = try { gate.lock.tryLock(200,TimeUnit.MILLISECONDS) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw TaskCancelled() }
                if (!acquired) continue
                try {
                    if (cancelled()) throw TaskCancelled()
                    return block()
                } finally { gate.lock.unlock() }
            }
            throw TaskCancelled()
        } finally {
            synchronized(active) { if (--gate.users==0) active.remove(key) }
        }
    }
}

// Only a cache miss waits for another writer. A minute and its two halves
// share a gate, then recheck disk to use any completed result.
internal object TranscriptLocks {
    private val locks = MediaWorkLocks<Pair<String,Long>>()
    fun <T> fill(source: String, minute: Long, cancelled: () -> Boolean = { false }, block: () -> T): T =
        locks.run(source to minute,cancelled,block)
}

/** Shared raw speech path. No translation, role detection or synthesis here. */
internal class TranscriptSource(
    private val context: Context, base: File, private val audio: AnalysisAudio,
    private val mode: Recognition, private val cloud: AsrProvider,
    private val duration: Long, private val slot: Long
) : Closeable {
    private val source = base.path
    private val raw = ScriptStore(File(base,"source"))
    private var input: SpeechInput? = null
    private val count = (duration+slot-1)/slot

    fun cached(index: Int) = sourceWindow(index,slot,duration) { raw.read(it) }

    fun recognize(index: Int, status: (String) -> Unit, cancelled: () -> Boolean): List<Cue> {
        val start = index*slot
        val end = minOf(start+slot,duration)
        return TranscriptLocks.fill(source,start/WINDOW_MS,cancelled) {
            cached(index)?.let { return@fill it }
            if (input == null) input = SpeechInput(context,mode,cloud)
            val pcm = audio.read(start,end,{ message,percent ->
                status(message + (percent?.let { " $it%" } ?: ""))
            },cancelled)
            status("识别人声 · 第 ${index+1} / $count 段")
            val cues = input!!.scan(pcm,cancelled) { a,b,recognize ->
                val key = "u$a-$b"
                raw.read(key)?.singleOrNull()?.text ?: recognize().also {
                    if (it.isNotBlank()) raw.save(key,listOf(Cue(a,b,it)))
                }
            }
            if (cancelled()) throw TaskCancelled()
            raw.save((if (slot == FAST_SLOT) "h" else "m")+index,cues)
        }
    }

    override fun close() {
        input?.close()
        input = null
    }
}

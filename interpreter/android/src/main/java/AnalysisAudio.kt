package app.interpreter.bili

import android.content.Context
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One clip/load owns one set of PCM windows. AAC decoding from two different
 * sync samples can change the waveform even well after a seek. Never splice
 * windows based on wall-clock time alone. Retain only complete read-only PCM.
 */
internal class PcmWindowCache(private val capacityMs: Long) {
    private class Entry(val originUs: Long, val requestedStart: Long, val pcm: PcmWindow) {
        val end get() = pcm.baseMs + pcm.samples.size/16
    }
    private val entries = ArrayDeque<Entry>()
    var retainedSamples = 0
        private set

    fun find(start: Long, end: Long, originUs: Long? = null): PcmWindow? {
        if (end <= start) return null
        val pcm = entries.lastOrNull {
            it.pcm.baseMs <= start && it.end >= end &&
                (it.requestedStart == start || originUs != null && originUs >= 0 && it.originUs == originUs)
        }?.pcm ?: return null
        val offset = ((start-pcm.baseMs)*16).toInt()
        val n = ((end-start)*16).toInt()
        return if (offset==0 && n==pcm.samples.size) pcm
        else PcmWindow(start,pcm.samples.copyOfRange(offset,offset+n))
    }

    fun put(originUs: Long, pcm: PcmWindow) {
        if (capacityMs <= 0 || pcm.samples.isEmpty() || pcm.sampleRate != 16_000) return
        val n = minOf(capacityMs*16,pcm.samples.size.toLong()).toInt()
        while (retainedSamples + n > capacityMs*16) retainedSamples -= entries.removeFirst().pcm.samples.size
        val offset = pcm.samples.size-n
        // The retained suffix of a long window still belongs to the original
        // decoder seek. Its first timestamp is NOT a new independent seek.
        val keep = if (offset == 0) pcm else PcmWindow(pcm.baseMs+offset/16,
            pcm.samples.copyOfRange(offset,pcm.samples.size))
        entries.addLast(Entry(originUs,pcm.baseMs,keep))
        retainedSamples += n
    }
}

// Shared only by clients of the same resolved clip. Serialization is on the
// calling worker, so there is no decoder thread polling an empty queue.
class AnalysisAudio(
    context: Context, private val clip: Clip, private val cookie: String?, recognition: Boolean,
    private val obsolete: () -> Boolean,
) {
    private val source = AudioSource(context,if (recognition) "asr-audio" else "multi-speaker")
    private val serial = ReentrantLock(true)
    private val budget = if (recognition) 60_000L else 5_000L
    @Volatile private var windows = PcmWindowCache(budget)
    private var file: File? = null
    private var size = 0L
    private var modified = 0L

    // Do not wait for a codec or download on the UI thread, even under memory pressure.
    fun trim() { windows = PcmWindowCache(budget) }

    fun read(start: Long, end: Long, status: (String,Int?) -> Unit,
             cancelled: () -> Boolean): PcmWindow {
        val stale = { obsolete() || cancelled() }
        if (stale()) throw TaskCancelled()
        return serial.withLock {
            if (stale()) throw TaskCancelled()
            var current = file
            if (current == null || current.length() != size || current.lastModified() != modified) {
                trim()
                // A re-open can race the previous activity while it is dropping its .part file.
                current = preparation.run(clip.cid,stale) {
                    // The two tabs can be decoding different videos. Retain
                    // active readers while sweeping stale download directories.
                    synchronized(readers) {
                        readers[this] = clip.cid
                        val keep = readers.keys.filterNot { it.obsolete() }.map { it.clip.cid }.toSet()
                        source.cleanup(keep + clip.cid)
                    }
                    source.prepare(clip,cookie,status,stale)
                }
                if (stale()) throw TaskCancelled()
                file = current
                size = current.length()
                modified = current.lastModified()
            }
            if (stale()) throw TaskCancelled()
            status("正在解码原声",null)
            source.decodeCached(current,start,end,windows,stale)
        }
    }

    private companion object {
        val preparation = MediaWorkLocks<Long>()
        val readers = java.util.WeakHashMap<AnalysisAudio,Long>()
    }
}

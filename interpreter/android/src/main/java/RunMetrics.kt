package app.interpreter.bili

// One meter per work stream. Only keep the active and most recent
// observation. No history of subtitles, account identifiers or response bodies.
internal data class WorkSample(
    val began: Long, val slot: Int = 0, val total: Int = 0,
    val mediaMs: Long = 0, val rows: Int = 0,
    val elapsed: Long? = null, val failed: Boolean = false, val usage: ModelUsage? = null,
    val task: String = ""
) {
    fun elapsedAt(now: Long) = elapsed ?: (now-began).coerceAtLeast(0)
    fun throughput(speed: Double): Double? {
        if (failed || elapsed == null || elapsed <= 0 || mediaMs <= 0 || speed <= 0 || !speed.isFinite()) return null
        return mediaMs / (elapsed * speed)
    }
}

internal class TaskMeter(private val concurrent: Boolean = false, private val clock: () -> Long) {
    private val running = ArrayList<WorkSample>()
    @Volatile var count = 0
        private set
    @Volatile var active: WorkSample? = null
        private set
    @Volatile var last: WorkSample? = null
        private set

    @Synchronized fun start(slot: Int = 0, total: Int = 0, mediaMs: Long = 0, rows: Int = 0,
                            task: String = ""): WorkSample {
        if (!concurrent) running.clear()
        val item = WorkSample(clock(),slot,total,mediaMs,rows,task=task)
        running.add(item)
        active = running.minByOrNull { it.slot }
        count = running.size
        return item
    }

    @Synchronized fun finish(sample: WorkSample, failed: Boolean = false, cancelled: Boolean = false,
                             usage: ModelUsage? = null) {
        val i = running.indexOfFirst { it === sample }
        if (i < 0) return
        running.removeAt(i)
        if (!cancelled) last = sample.copy(elapsed=sample.elapsedAt(clock()),failed=failed,usage=usage)
        active = running.minByOrNull { it.slot }
        count = running.size
    }

    @Synchronized fun clear() {
        running.clear()
        count = 0
        last = null
        active = null
    }

    inline fun <T> measure(slot: Int = 0, total: Int = 0, mediaMs: Long = 0, rows: Int = 0,
                           usage: () -> ModelUsage? = { null }, task: String = "", block: () -> T): T {
        val sample = start(slot,total,mediaMs,rows,task)
        try {
            val result = block()
            finish(sample,usage=usage())
            return result
        } catch (error: Throwable) {
            finish(sample,failed=true,cancelled=error is TaskCancelled)
            throw error
        }
    }
}

internal data class ModelUsage(val input: Int, val output: Int, val reasoning: Int, val cached: Int = -1)

// Each load owns its measurements. Workers finishing after a switch only update
// the old instance. Reading the dashboard never takes a scheduler lock.
class RunMetrics(clock: () -> Long) {
    internal val link = TaskMeter(clock=clock)
    internal val subtitles = TaskMeter(clock=clock)
    internal val recognition = TaskMeter(clock=clock)
    internal val translation = TaskMeter(true,clock)
    internal val analysis = TaskMeter(true,clock)
    internal val output = TranslationThroughput()
    @Volatile internal var goLimit = 1
    @Volatile internal var goWindowMs = 0L
    @Volatile internal var embeddedChinese = false

    internal fun waitingForScript(): String {
        val a = analysis.active
        val t = translation.active
        val r = recognition.active
        val first = minOf(a?.slot ?: Int.MAX_VALUE,t?.slot ?: Int.MAX_VALUE,r?.slot ?: Int.MAX_VALUE)
        return when {
            a != null && first == a.slot -> "等待"+a.task.ifBlank { "断句与语气" }
            t != null && first == t.slot -> "等待翻译"
            r != null -> "等待语音识别"
            else -> "等待中文脚本"
        }
    }
}

// Called by the single script owner after validation, once per delivered
// span. Include overlaps only once even if replies completed out of order.
internal class TranslationThroughput {
    private data class Span(val start: Long, val end: Long, val media: Long)
    private val spans = ArrayDeque<Span>(ResourceScheduler.MAX_GO_REQUESTS)
    @Volatile var recent: WorkSample? = null
        private set

    fun clear() {
        spans.clear()
        recent = null
    }

    fun delivered(start: Long, end: Long, media: Long) {
        if (end <= start || media <= 0) return
        if (spans.size == ResourceScheduler.MAX_GO_REQUESTS) spans.removeFirst()
        spans.addLast(Span(start,end,media))
        val began = spans.minOf { it.start }
        recent = WorkSample(began,mediaMs=spans.sumOf { it.media },rows=spans.size,
            elapsed=spans.maxOf { it.end }-began)
    }
}

internal data class ProcessSample(val timeMs: Long, val cpuMs: Long, val residentBytes: Long?) {
    fun coresSince(old: ProcessSample?): Double? {
        if (old == null || old.cpuMs > cpuMs || old.timeMs >= timeMs) return null
        // Sum over all application threads. A value above one is normal.
        return (cpuMs-old.cpuMs).toDouble() / (timeMs-old.timeMs)
    }
}

internal class SamplingSession {
    var token = 0
        private set
    private var active = false
    private var previous: ProcessSample? = null
    fun resume(): Boolean {
        if (active) return false
        active = true
        return true
    }
    fun pause() {
        active = false
        token++
        previous = null
    }
    fun deliver(key: Int, point: ProcessSample, render: (ProcessSample,Double?) -> Unit): Boolean {
        if (!active || key != token) return false
        val cores = point.coresSince(previous)
        previous = point
        render(point,cores)
        return active && key == token
    }
}

internal fun residentBytes(statm: String, pageSize: Long): Long? {
    val fields = statm.trim().split(' ',limit=3)
    val pages = fields.getOrNull(1)?.toLongOrNull() ?: return null
    if (pageSize <= 0 || pages <= 0 || pages > Long.MAX_VALUE/pageSize) return null
    return pages*pageSize
}

internal data class SpeechLoad(
    val waiting: Int, val limit: Int, val activeMs: Long?, val lastMs: Long?,
    val reserve: Long?, val playing: Boolean, val fallbacks: Int, val finished: Int
)

internal fun shortTime(ms: Long): String {
    val n = ms.coerceAtLeast(0)
    return when {
        n < 1000 -> "$n 毫秒"
        n < 60_000 -> "${n / 1000}.${n / 100 % 10} 秒"
        else -> "${n / 60_000} 分 ${n / 1000 % 60} 秒"
    }
}

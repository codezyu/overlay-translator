package app.interpreter.bili

import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal typealias GoWork<T> = (cancelled: () -> Boolean) -> T
internal typealias GoFollow<T> = (previous: T, current: T, cancelled: () -> Boolean) -> T

// The script worker is the only owner of the ordered map. Network workers
// see immutable requests, never the timeline, the cast roster or the cache.
// Completed results still occupy a slot until the preceding text is published.
internal class GoScriptQueue<T> : AutoCloseable {
    // Keep the translation separate from its optional analysis. A later
    // window needs the previous translation, never its tone or a UI commit.
    private class Job<T>(val text: CompletableFuture<T>, val result: CompletableFuture<T>)
    private val jobs = linkedMapOf<Int,Job<T>>()
    private val pool = ThreadPoolExecutor(ResourceScheduler.MAX_GO_REQUESTS,
        ResourceScheduler.MAX_GO_REQUESTS,15L,TimeUnit.SECONDS,LinkedBlockingQueue()) { run ->
        Thread(run,"interpreter-go").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    @Volatile private var generation = 0L
    val pending get() = jobs.size
    operator fun contains(index: Int) = index in jobs

    fun reset() {
        generation++
        jobs.values.forEach { it.result.cancel(false); it.text.cancel(false) }
        jobs.clear()
        pool.purge()
    }

    // A serial request uses the existing script thread. To overlap requests,
    // start the current one before trying to assemble any following window.
    fun receive(index: Int, limit: Int, first: GoWork<T>,
                expandAfterMs: ((Int) -> Long?)? = null,
                follow: ((Int) -> GoFollow<T>?)? = null, next: (Int) -> GoWork<T>?): T {
        require(limit in 1..ResourceScheduler.MAX_GO_REQUESTS)
        if (jobs.isNotEmpty() && jobs.keys.first() != index) reset()
        val epoch = generation
        val cancelled = { generation != epoch }
        if (limit == 1 && jobs.isEmpty() && expandAfterMs == null) return first(cancelled)
        fun send(slot: Int, work: GoWork<T>) {
            val previous = jobs[slot-1]?.text
            val prepare = if (previous != null) follow?.invoke(slot) else null
            val text = CompletableFuture.supplyAsync({
                if (cancelled()) throw TaskCancelled()
                work(cancelled)
            },pool)
            // A follow-up replaces its own finished HTTP call. No worker
            // waits for a sibling, and all stages share the same pool.
            val result = if (previous == null || prepare == null) text
                else previous.thenCombineAsync(text,{ left,right ->
                    if (cancelled()) throw TaskCancelled()
                    prepare(left,right,cancelled)
                },pool)
            jobs[slot] = Job(text,result)
        }
        try {
            if (index !in jobs) send(index,first)
            var target = limit
            val head = jobs.getValue(index).result
            while (!head.isDone) {
                while (jobs.size < target && jobs.values.none {
                        it.text.isCompletedExceptionally || it.result.isCompletedExceptionally }) {
                    val slot = index+jobs.size
                    val work = next(slot) ?: break
                    send(slot,work)
                }
                if (target >= ResourceScheduler.MAX_GO_REQUESTS || jobs.size < target) break
                val wait = expandAfterMs?.invoke(target) ?: break
                try {
                    head.get(wait.coerceAtLeast(1),TimeUnit.MILLISECONDS)
                    break
                } catch (_: TimeoutException) {
                    // Only wake at another playback deadline. No polling or
                    // duplicate request for the current piece of dialogue.
                    target++
                }
            }
            val value = head.get()
            jobs.remove(index)
            return value
        } catch (e: Exception) {
            reset()
            when (e) {
                is ExecutionException -> throw e.cause ?: e
                is CancellationException, is InterruptedException -> throw TaskCancelled()
                else -> throw e
            }
        }
    }

    override fun close() {
        reset()
        pool.shutdown()
    }
}

internal data class GoReply(val rows: List<RenderedCue>, val started: Long, val elapsedMs: Long,
                            val retried: Boolean, val carried: Int,
                            val analysis: SentenceResult? = null)

// A request can span several consecutive windows, or cover one window in
// parallel with its neighbours. All requests for one clip share the same ID.
internal class GoScriptRequests(
    private val options: DubbingOptions, private val session: String, private val chinese: Boolean,
    private val metrics: RunMetrics, private val total: Int, private val cancelled: () -> Boolean,
    private val position: () -> Long, private val speed: () -> Double, private val status: (Int,String) -> Unit,
    private val clock: () -> Long
) {
    @Volatile var current = -1

    fun plan(index: Int, request: TranslationBatch, cast: CastConfig?, mediaMs: Long, scriptEnd: Long,
             firstWindow: Int, carried: Int, label: String): GoWork<GoReply> = { discarded ->
        val stale = { discarded() || cancelled() }
        if (stale()) throw TaskCancelled()
        val started = clock()
        val api = DubbingApi(options,session,stale)
        val group = request.cues
        var message = label
        fun progress(text: String) { if (index == current && !stale()) status(index,text) }
        val response = requestBatch<RenderedCue>(group.size,stale,
            { retry -> message = retry.label(); progress(message) },firstWindow,{ it.coverage() }) { start,end ->
            val part = group.subList(start,end)
            val timeout = batchTimeout(end-start > firstWindow,scriptEnd-position(),speed())
            val coverage = when {
                start == 0 && end == group.size -> mediaMs
                start == 0 && end == firstWindow -> minOf(mediaMs,FAST_SLOT)
                else -> (part.last().end-part.first().start).coerceAtLeast(0L)
            }
            val action = message
            var usage: ModelUsage? = null
            api.onUsage = { usage = it }
            metrics.translation.measure(index+1,total,coverage,part.size,{ usage }) {
                api.translate(part.map { it.text },chinese,request.left(start),request.right(end),
                    request.gaps(start,end),cast,timeout,if (chinese) null else request.boundaries(start,end)) { seconds ->
                    progress("$action · 已等 $seconds 秒")
                }.also { if (stale()) throw TaskCancelled() }
            }
        }
        GoReply(response.rows,started,clock()-started,response.retried,carried)
    }
}

package app.interpreter.bili

import java.io.EOFException
import java.net.SocketTimeoutException
import org.json.JSONException

// Only speculative work can be shortened. Allow a slow model its normal
// timeout on the smallest useful request and in explicit wait-for-all mode.
internal fun batchTimeout(speculative: Boolean, remaining: Long, speed: Double): Int =
    if (!speculative) 180_000
    else (remaining / speed.coerceIn(0.25,4.0) * 0.75).toInt().coerceIn(30_000,180_000)

internal class InvalidTranslation(cause: Exception, message: String = "译文格式或条数异常") :
    IllegalStateException(message,cause)

internal data class BatchRetry(val cause: Exception, val count: Int, val priority: Int?) {
    fun label(): String {
        val action = if (priority == null) "拆分重试 · $count 条" else "优先补当前段 · $priority / $count 条"
        return "${analysisFailure(cause)} · $action"
    }
}

internal data class BatchResult<T>(val rows: List<T>, val retried: Boolean)

// A response is either the whole request or exactly the first publishable
// window (including the previous unfinished tail). Never publish half a slot.
// Only split failures that smaller requests can resolve. In particular, don't
// multiply requests on authentication, quota or cancellation errors.
internal fun <T> requestBatch(count: Int, cancelled: () -> Boolean, retry: (BatchRetry) -> Unit,
                              firstWindow: Int = count, covered: (List<T>) -> Int = { it.size },
                              send: (Int,Int) -> List<T>): BatchResult<T> {
    require(firstWindow in 1..count || (firstWindow == 0 && count == 0))
    var retried = false
    fun part(start: Int, end: Int, depth: Int): List<T> {
        if (cancelled()) throw TaskCancelled()
        try {
            val rows = send(start,end)
            if (cancelled()) throw TaskCancelled()
            if (covered(rows) != end-start) throw InvalidTranslation(IllegalArgumentException())
            return rows
        } catch (e: Exception) {
            if (cancelled()) throw TaskCancelled()
            if (e !is InvalidTranslation && e !is SocketTimeoutException &&
                e !is EOFException && e !is JSONException) throw e
            if (depth >= 4 || end-start <= 1) throw e
            retried = true
            if (depth == 0 && firstWindow < count) {
                retry(BatchRetry(e,count,firstWindow))
                return part(0,firstWindow,depth+1)
            }
            retry(BatchRetry(e,end-start,null))
            val mid = (start+end)/2
            return part(start,mid,depth+1) + part(mid,end,depth+1)
        }
    }
    val rows = if (count == 0) emptyList() else part(0,count,0)
    return BatchResult(rows,retried)
}

// Preserve the neighbouring dialogue even on a short recovery request.
internal class TranslationBatch(
    val cues: List<Cue>, private val before: List<String>, private val after: List<String>,
    private val cuts: Set<Int> = emptySet()
) {
    fun boundaries(start: Int, end: Int) = cuts.asSequence().filter { it > start && it < end }.map { it-start }.toSet()
    fun left(start: Int) = (before + cues.subList(maxOf(0,start-24),start).map { it.text }).takeLast(24)
    fun right(end: Int) = (cues.subList(end,minOf(cues.size,end+24)).map { it.text } + after).take(24)
    fun gaps(start: Int, end: Int) = (start until end).map { n ->
        cues.getOrNull(n+1)?.let { it.start-cues[n].end } ?: 0L
    }
}

// Adjacent requests may run together only at a plausible turn boundary.
// Otherwise retain the normal sequential path so the unfinished lines can
// be retranslated with the next window once their boundaries are known.
internal fun parallelBoundary(left: Cue?, right: Cue?): Boolean {
    if (left == null || right == null || left.reading.openEnd || left.reading.join) return false
    if (right.start-left.end > 1_200L) return true
    return left.endsStatement()
}

internal fun Cue.endsStatement(): Boolean {
    val sentence = text.trimEnd().trimEnd('"','\'','”','’','」','』',')','）').trimEnd()
    if (sentence.isEmpty() || sentence.endsWith("...")) return false
    return sentence.last() in "。！？.?!"
}

// Earlier translations remain available to the peer, followed by the
// not-yet-translated original dialogue immediately preceding its slot.
internal fun parallelContext(previous: List<String>, pending: List<List<Cue>>): List<String> =
    (previous + pending.flatten().map { it.text }).takeLast(24)

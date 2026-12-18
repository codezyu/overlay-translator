package app.interpreter.bili

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

// 多人配音的纯逻辑：时间轴、声纹登记、字幕归属和音色分配。不依赖 Android，便于 JVM 单元测试。
// 时间和权重单位均为毫秒；声纹向量为单位长度浮点数组。

data class Turn(val startMs: Long, val endMs: Long, val speakerId: Int)

data class SpeakerProfile(
    val id: Int,
    val centroid: FloatArray,
    val weight: Float,
    val sampleRange: LongArray,
)

// 一个分析窗口内某个局部说话人的结果。segments 已裁到窗口保留区间，speakerId 为窗口内局部编号。
data class WindowSpeaker(
    val localId: Int,
    val embedding: FloatArray?,
    val cleanMs: Float,
    val segments: List<Turn>,
    val sampleRange: LongArray? = null,
)

class TaskCancelled : Exception("已取消")

// 合并同一说话人相邻或相交的区间；不同说话人重叠的部分从各自的区间里剔除。
fun cleanTurns(turns: List<Turn>): List<Turn> {
    val bySpeaker = sortedMapOf<Int, MutableList<LongArray>>()
    for (t in turns) {
        if (t.speakerId < 0 || t.endMs <= t.startMs) continue
        bySpeaker.getOrPut(t.speakerId) { mutableListOf() }.add(longArrayOf(t.startMs, t.endMs))
    }
    if (bySpeaker.isEmpty()) return emptyList()
    val merged = bySpeaker.mapValues { (_, list) -> mergeIntervals(list) }
    val out = ArrayList<Turn>()
    for ((speaker, own) in merged) {
        var holes = emptyList<LongArray>()
        for ((other, list) in merged) {
            if (other != speaker) holes = mergeIntervals(holes + list)
        }
        for (r in subtractIntervals(own, holes)) out.add(Turn(r[0], r[1], speaker))
    }
    out.sortWith(compareBy<Turn> { it.startMs }.thenBy { it.endMs }.thenBy { it.speakerId })
    return out
}

internal fun mergeIntervals(intervals: List<LongArray>): List<LongArray> {
    val sorted = intervals.filter { it[1] > it[0] }
        .map { longArrayOf(it[0], it[1]) }
        .sortedWith(compareBy({ it[0] }, { it[1] }))
    val out = ArrayList<LongArray>(sorted.size)
    for (r in sorted) {
        val last = out.lastOrNull()
        if (last != null && r[0] <= last[1]) {
            if (r[1] > last[1]) last[1] = r[1]
        } else out.add(longArrayOf(r[0], r[1]))
    }
    return out
}

internal fun subtractIntervals(base: List<LongArray>, holes: List<LongArray>): List<LongArray> {
    if (holes.isEmpty()) return base
    val out = ArrayList<LongArray>()
    for (r in base) {
        var start = r[0]
        val end = r[1]
        for (h in holes) {
            if (h[1] <= start) continue
            if (h[0] >= end) break
            if (h[0] > start) out.add(longArrayOf(start, minOf(h[0], end)))
            if (h[1] >= end) {
                start = end
                break
            }
            start = maxOf(start, h[1])
        }
        if (start < end) out.add(longArrayOf(start, end))
    }
    return out
}

fun coveredBy(ranges: List<LongArray>, startMs: Long, endMs: Long): Boolean {
    if (endMs <= startMs) return true
    for (r in mergeIntervals(ranges)) {
        if (r[1] <= startMs) continue
        if (r[0] > startMs) return false
        if (r[1] >= endMs) return true
    }
    return false
}

// 按说话人累计与字幕的重叠时长。先合并同一人区间并剔除多人同时发言的部分；
// 单人重叠严格超过字幕时长的一半才归属该人，其余保持 -1（默认音色）。
object SpeakerMatcher {
    fun assign(bounds: LongArray, turns: List<Turn>, covered: ((Long, Long) -> Boolean)? = null): IntArray {
        val count = bounds.size / 2
        val out = IntArray(count) { -1 }
        val cleaned = cleanTurns(turns)
        if (cleaned.isEmpty()) return out
        for (i in 0 until count) {
            val start = bounds[2 * i]
            val end = bounds[2 * i + 1]
            if (end <= start) continue
            if (covered != null && !covered(start, end)) continue
            val duration = end - start
            val totals = HashMap<Int, Long>()
            for (t in cleaned) {
                if (t.startMs >= end) break
                if (t.endMs <= start) continue
                val overlap = minOf(end, t.endMs) - maxOf(start, t.startMs)
                if (overlap > 0) totals[t.speakerId] = (totals[t.speakerId] ?: 0L) + overlap
            }
            var best = -1
            var bestMs = 0L
            for ((speaker, ms) in totals) {
                if (ms > bestMs) {
                    bestMs = ms
                    best = speaker
                }
            }
            if (best >= 0 && bestMs * 2 > duration) out[i] = best
        }
        return out
    }
}

// 分析窗口 [startMs, endMs)：首窗 15 秒，之后每窗 30 秒，相邻重叠 5 秒（每次前进 25 秒）。
// 相邻窗口的重叠区以中点为归属边界：窗口 0 保留 [0,12.5)，窗口 1 保留 [12.5,37.5)，窗口 2 保留 [37.5,62.5)…
// 已知视频时长时，最后一窗保留到视频结束。提前量为 90 秒。
data class AnalysisWindow(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val retainedStartMs: Long,
    val retainedEndMs: Long,
)

class WindowPlanner(
    val firstWindowMs: Long = 15_000L,
    val windowMs: Long = 30_000L,
    val overlapMs: Long = 5_000L,
    val lookaheadMs: Long = 90_000L,
) {
    val advanceMs: Long get() = windowMs - overlapMs

    init {
        require(windowMs > overlapMs && firstWindowMs > overlapMs && overlapMs > 0 && overlapMs % 2L == 0L)
    }

    fun window(index: Int): AnalysisWindow {
        require(index >= 0) { "index < 0" }
        val start = if (index == 0) 0L else firstWindowMs - overlapMs + (index - 1) * advanceMs
        val end = start + if (index == 0) firstWindowMs else windowMs
        val retainedStart = if (index == 0) 0L else start + overlapMs / 2
        val retainedEnd = end - overlapMs / 2
        return AnalysisWindow(index, start, end, retainedStart, retainedEnd)
    }

    fun indexFor(positionMs: Long): Int {
        val pos = positionMs.coerceAtLeast(0L)
        val boundary0 = firstWindowMs - overlapMs / 2
        if (pos < boundary0) return 0
        return 1 + ((pos - boundary0) / advanceMs).toInt()
    }

    fun effective(window: AnalysisWindow, durationMs: Long): AnalysisWindow? {
        if (durationMs <= 0L) return window
        if (window.retainedStartMs >= durationMs) return null
        if (window.endMs <= durationMs && window.retainedEndMs <= durationMs) return window
        return window.copy(
            endMs = minOf(window.endMs, durationMs),
            retainedEndMs = minOf(window.retainedEndMs, durationMs),
        )
    }

    // 从播放位置所在窗口向后找第一个未完成窗口；分析领先播放超过提前量时返回 null 等待。
    // 视频结束后一直补到末尾；完成后把最后一窗保留到视频结尾。
    fun nextWindow(positionMs: Long, durationMs: Long, ended: Boolean, done: Set<Int>): AnalysisWindow? {
        val pos = positionMs.coerceAtLeast(0L)
        val limit = when {
            durationMs > 0L -> durationMs
            ended -> maxOf(pos, 1L)
            else -> 0L
        }
        var idx = indexFor(pos)
        if (limit > 0L && idx > 0 && window(idx).retainedStartMs >= limit) idx--
        val horizon = if (ended) Long.MAX_VALUE else pos + lookaheadMs
        while (idx < MAX_INDEX) {
            val w = window(idx)
            if (!ended && w.startMs > horizon) return null
            val eff = effective(w, limit) ?: return null
            if (idx !in done) return eff
            idx++
        }
        return null
    }

    companion object {
        const val MAX_INDEX = 100_000
    }
}

// 跨窗口声纹登记阈值初值（方案里标注需用人工标注访谈校准）。
const val SPEAKER_MATCH_THRESHOLD = 0.65f
const val SPEAKER_NEW_THRESHOLD = 0.5f
const val SPEAKER_MARGIN = 0.05f
const val SPEAKER_MIN_NEW_SPEECH_MS = 1_500f
const val SPEAKER_MAX_COUNT = 12

// 跨窗口声纹登记。阈值是方案里的初值，需用人工标注访谈校准。
class SpeakerRegistry(
    private val matchThreshold: Float = SPEAKER_MATCH_THRESHOLD,
    private val newThreshold: Float = SPEAKER_NEW_THRESHOLD,
    private val margin: Float = SPEAKER_MARGIN,
    private val minNewSpeechMs: Float = SPEAKER_MIN_NEW_SPEECH_MS,
    private val maxSpeakers: Int = SPEAKER_MAX_COUNT,
) {
    private val ids = mutableListOf<Int>()
    private val sums = HashMap<Int, FloatArray>()
    private val centers = HashMap<Int, FloatArray>()
    private val weights = HashMap<Int, Float>()
    private val sampleRanges = HashMap<Int, LongArray>()
    private var nextId = 0
    private val counted = mutableListOf<LongArray>()

    val speakerCount: Int get() = ids.size

    fun profiles(): List<SpeakerProfile> = ids.sorted().map { id ->
        SpeakerProfile(
            id = id,
            centroid = centers[id]?.copyOf() ?: FloatArray(0),
            weight = weights[id] ?: 0f,
            sampleRange = sampleRanges[id]?.copyOf() ?: longArrayOf(0L, 0L),
        )
    }

    fun sampleRange(id: Int): LongArray? = sampleRanges[id]?.copyOf()

    fun countedRanges(): List<LongArray> = counted.map { it.copyOf() }

    // 输入一个窗口里各局部说话人的结果，返回 局部编号 -> 全局编号（-1 表示未知）。
    // 窗口内匹配到同一旧编号的两个局部类别会冲突，保留得分高的，另一个记为未知。
    fun assign(speakers: List<WindowSpeaker>): Map<Int, Int> {
        val ordered = speakers.filter { it.segments.isNotEmpty() }
            .sortedWith(compareBy<WindowSpeaker>({ it.segments.minOf { s -> s.startMs } }, { it.localId }))

        class Candidate(
            val ws: WindowSpeaker,
            val emb: FloatArray,
            val cleanMs: Float,
            val unseenMs: Float,
        ) {
            var bestId = -1
            var best = Float.NEGATIVE_INFINITY
            var second = Float.NEGATIVE_INFINITY
            var matchId = -1
            var score = 0f
            var create = false
            var global = -1
        }

        val cands = ArrayList<Candidate>(ordered.size)
        for (ws in ordered) {
            val emb = ws.embedding?.let { normalized(it) } ?: continue
            val cleanMs = ws.segments.sumOf { (it.endMs - it.startMs).coerceAtLeast(0L) }.toFloat()
            val unseenMs = unseenDuration(ws.segments, counted)
            val c = Candidate(ws, emb, cleanMs, unseenMs)
            for (id in ids) {
                val center = centers[id] ?: continue
                if (center.size != emb.size) continue
                val score = dot(emb, center)
                if (score > c.best) {
                    c.second = c.best
                    c.best = score
                    c.bestId = id
                } else if (score > c.second) {
                    c.second = score
                }
            }
            val hasCandidate = c.bestId >= 0
            when {
                hasCandidate && c.best >= matchThreshold && (ids.size == 1 || c.best - c.second >= margin) -> {
                    c.matchId = c.bestId
                    c.score = c.best
                }
                !hasCandidate || c.best < newThreshold -> {
                    if (cleanMs >= minNewSpeechMs && ids.size < maxSpeakers) c.create = true
                }
                // 最高分在 [newThreshold, matchThreshold) 或与第二名差距不足：暂记未知，不新建也不更新。
            }
            cands.add(c)
        }

        val winners = HashMap<Int, Candidate>()
        for (c in cands) {
            if (c.matchId < 0) continue
            val prev = winners[c.matchId]
            if (prev == null || c.score > prev.score) {
                if (prev != null) prev.matchId = -1
                winners[c.matchId] = c
            } else {
                c.matchId = -1
            }
        }
        for (c in cands) {
            if (c.matchId >= 0) c.global = c.matchId
        }
        for (c in cands) {
            if (!c.create || c.global >= 0) continue
            if (ids.size >= maxSpeakers) continue
            val id = nextId++
            ids.add(id)
            c.global = id
            val w = c.cleanMs.coerceAtLeast(0f)
            sums[id] = scale(c.emb, w)
            centers[id] = c.emb.copyOf()
            weights[id] = w
            c.ws.sampleRange?.let { sampleRanges[id] = it.copyOf() }
        }

        for (c in cands) {
            val id = c.global
            if (id < 0) continue
            if (c.matchId >= 0) {
                if (c.unseenMs > 0f) {
                    val existing = centers[id]
                    val sum = sums[id]
                    if (existing != null && sum != null && existing.size == c.emb.size && sum.size == c.emb.size) {
                        addScaled(sum, c.emb, c.unseenMs)
                        weights[id] = (weights[id] ?: 0f) + c.unseenMs
                        normalized(sum)?.let { centers[id] = it }
                    }
                }
                val old = sampleRanges[id]
                val range = c.ws.sampleRange
                if (range != null && (old == null || range[1] - range[0] > old[1] - old[0])) {
                    sampleRanges[id] = range.copyOf()
                }
            }
            // 已采用（匹配或新建）的片段记为已计入，回放区/重叠区不重复累计权重。
            val merged = mergeIntervals(counted + c.ws.segments.map { longArrayOf(it.startMs, it.endMs) })
            counted.clear()
            counted.addAll(merged)
        }

        val result = HashMap<Int, Int>()
        for (c in cands) result[c.ws.localId] = c.global
        for (ws in speakers) if (ws.localId !in result) result[ws.localId] = -1
        return result
    }

    private fun unseenDuration(segments: List<Turn>, counted: List<LongArray>): Float {
        if (segments.isEmpty()) return 0f
        val own = mergeIntervals(segments.map { longArrayOf(it.startMs, it.endMs) })
        val fresh = subtractIntervals(own, counted)
        var total = 0L
        for (r in fresh) total += r[1] - r[0]
        return total.toFloat()
    }
}

private fun normalized(v: FloatArray): FloatArray? {
    if (v.isEmpty()) return null
    var sum = 0.0
    for (x in v) {
        if (!x.isFinite()) return null
        sum += x.toDouble() * x
    }
    val norm = sqrt(sum).toFloat()
    if (norm < 1e-6f) return null
    return FloatArray(v.size) { v[it] / norm }
}

private fun dot(a: FloatArray, b: FloatArray): Float {
    var s = 0f
    for (i in a.indices) s += a[i] * b[i]
    return s
}

private fun scale(v: FloatArray, k: Float): FloatArray = FloatArray(v.size) { v[it] * k }

private fun addScaled(dest: FloatArray, src: FloatArray, k: Float) {
    for (i in dest.indices) dest[i] += src[i] * k
}

// 本次会话内各音色包的说话人 -> sid 分配。手动选择优先；自动分配按编号顺序取未占用的 sid；
// 切换音色包时按新包重新查表，切回时恢复之前的选择。音色用尽时映射中不出现该说话人，播放器用默认音色。
class VoiceAssignments {
    private val manual = HashMap<String, HashMap<Int, Int>>()
    private val auto = HashMap<String, HashMap<Int, Int>>()

    fun chooseManual(packId: String, speakerId: Int, sid: Int?) {
        val map = manual.getOrPut(packId) { HashMap() }
        if (sid == null) map.remove(speakerId) else map[speakerId] = sid
    }

    fun manualSid(packId: String, speakerId: Int): Int? = manual[packId]?.get(speakerId)

    fun isManual(packId: String, speakerId: Int): Boolean = manual[packId]?.containsKey(speakerId) == true

    fun sids(packId: String, speakerIds: Collection<Int>, speakers: Int): Map<Int, Int> {
        if (speakers <= 0) return emptyMap()
        val manualMap = manual[packId].orEmpty()
        val autoMap = auto.getOrPut(packId) { HashMap() }
        val used = HashSet<Int>()
        val result = LinkedHashMap<Int, Int>()
        val sorted = speakerIds.distinct().sorted()
        for (id in sorted) {
            val m = manualMap[id] ?: continue
            if (m in 0 until speakers) {
                result[id] = m
                used.add(m)
            }
        }
        for (id in sorted) {
            if (id in result) continue
            val prev = autoMap[id]
            if (prev != null && prev in 0 until speakers && prev !in used) {
                result[id] = prev
                used.add(prev)
                continue
            }
            var sid = 0
            while (sid < speakers && sid in used) sid++
            if (sid < speakers) {
                autoMap[id] = sid
                result[id] = sid
                used.add(sid)
            } else {
                autoMap.remove(id)
            }
        }
        val entries = autoMap.entries.iterator()
        while (entries.hasNext()) {
            if (entries.next().value !in 0 until speakers) entries.remove()
        }
        return result
    }
}

fun resampleLinear(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
    if (input.isEmpty() || fromRate <= 0 || toRate <= 0 || fromRate == toRate) return input.copyOf()
    val outSize = maxOf(1, (input.size.toLong() * toRate / fromRate).toInt())
    val out = FloatArray(outSize)
    val step = fromRate.toDouble() / toRate
    for (i in 0 until outSize) {
        val pos = i * step
        val i0 = pos.toInt()
        if (i0 >= input.size - 1) {
            out[i] = if (i0 < input.size) input[input.size - 1] else 0f
        } else {
            val frac = (pos - i0).toFloat()
            out[i] = input[i0] * (1f - frac) + input[i0 + 1] * frac
        }
    }
    return out
}

// 16-bit 单声道 PCM WAV，供试听播放。
fun writeWavMono16k(file: File, samples: FloatArray, sampleRate: Int = 16_000) {
    val dataSize = samples.size * 2
    val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
    buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
    buffer.putInt(36 + dataSize)
    buffer.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
    buffer.putInt(16)
    buffer.putShort(1.toShort())
    buffer.putShort(1.toShort())
    buffer.putInt(sampleRate)
    buffer.putInt(sampleRate * 2)
    buffer.putShort(2.toShort())
    buffer.putShort(16.toShort())
    buffer.put("data".toByteArray(Charsets.US_ASCII))
    buffer.putInt(dataSize)
    for (s in samples) {
        val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().coerceIn(-32768, 32767)
        buffer.putShort(v.toShort())
    }
    file.parentFile?.mkdirs()
    FileOutputStream(file).use { it.write(buffer.array()) }
}

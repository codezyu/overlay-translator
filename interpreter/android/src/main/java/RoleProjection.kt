package app.interpreter.bili

import java.util.concurrent.Executor

// One owner per clip. The main thread only exchanges immutable input/output snapshots.
// At most one window is waiting for acknowledgement. Repeated non-acoustic updates
// replace the pending projection, never its window.
internal class RoleProjection(
    max: Int,
    private val pool: Executor,
    private val post: (Runnable) -> Unit,
    private val publish: (RoleSnapshot) -> Unit,
    private val failed: () -> Unit
) {
    private val analysis = RoleAnalysis(max)
    private var running = false
    private var pending: RoleRequest? = null
    private var window: RoleWindow? = null
    private var closed = false

    fun update(request: RoleRequest, addition: RoleWindow? = null) {
        if (closed) { addition?.done?.invoke(false); return }
        if (addition != null) {
            check(window == null)
            window = addition
        }
        pending = request
        runNext()
    }

    private fun runNext() {
        if (running || closed) return
        val request = pending ?: return
        val next = window
        pending = null
        window = null
        running = true
        pool.execute {
            val result = runCatching { analysis.project(request,next) }
            post(Runnable {
                running = false
                next?.done?.invoke(!closed && result.isSuccess)
                if (closed) return@Runnable
                // A new script, correction or seek arrived while computing. The
                // accepted window stays in the timeline but stale UI never wins.
                if (pending != null) runNext()
                else result.fold(publish) { failed() }
            })
        }
    }

    fun close() {
        closed = true
        window?.done?.invoke(false)
        window = null
        pending = null
    }
}

internal class RoleRequest(
    val track: Track, val title: String, val config: CastConfig, val ended: Boolean,
    val hints: Map<CueTime,CastHint>, val merged: Map<Int,Int>, val names: Map<Int,String>,
    val approved: (Int) -> Int?, val memory: RoleMemory, val separateSamples: Boolean
)

internal class RoleWindow(val interval: AnalysisWindow, val result: WindowResult, val done: (Boolean)->Unit)

internal class RoleSnapshot(
    val ids: IntArray, val counts: Map<Int,Int>, val turns: List<Turn>, val memory: RoleMemory,
    val types: Map<Int,VoiceType>, val sampleIds: Map<Int,Int>, val samples: Map<Int,FloatArray>,
    val references: Map<Int,FloatArray>, val candidates: Map<Int,DeepSample>,
    val compared: Map<Int,Int>, val revision: Int
)

private class RoleAnalysis(max: Int) {
    private val timeline = SpeakerTimeline(max)
    private val registers = mutableMapOf<Int,VoiceType>()
    private val samples = mutableMapOf<Int,FloatArray>()
    private val references = mutableMapOf<Int,FloatArray>()
    private val candidates = mutableMapOf<Int,DeepSample>()
    private val compared = mutableMapOf<Int,Int>()
    private var previous: IntArray? = null
    private var revision = 0

    private fun commit(window: AnalysisWindow, result: WindowResult) {
        val mapping = timeline.commit(window,result.speakers)
        for (ws in result.speakers) {
            val global = mapping[ws.localId] ?: -1
            if (global < 0) continue
            val options = result.deep[ws.localId].orEmpty()
            compared[global] = (compared[global] ?: 0)+options.size
            options.maxByOrNull { it.quality }?.let {
                if (it.quality > (candidates[global]?.quality ?: 0.0)) candidates[global] = it
            }
            result.references[ws.localId]?.let { ref ->
                if (ref.size >= (references[global]?.size ?: 0)) references[global] = ref
            }
            result.registers[ws.localId]?.let { registers.putIfAbsent(global,it) }
            val range = ws.sampleRange
            if (range != null && range.size == 2 && range[1] > range[0]) {
                val wanted = ((range[1]-range[0])*result.pcm.sampleRate/1000).toInt()
                if (wanted > (samples[global]?.size ?: 0)) {
                    slicePcm(result.pcm,range[0],range[1])?.takeIf { it.isNotEmpty() }?.let { samples[global] = it }
                }
            }
        }
        revision++
    }

    fun project(req: RoleRequest, addition: RoleWindow?): RoleSnapshot {
        if (addition != null) commit(addition.interval,addition.result)
        val t = req.track
        val resolution = RoleResolver.resolve(t,req.title,req.config,timeline.assign(t.bounds,req.ended),
            req.hints,req.merged,req.approved) { req.config.names[it] ?: req.names[it] ?: "说话人 ${it+1}" }
        val votes = resolution.votes
        val types = VoiceLocks()
        if (req.config.types.isEmpty()) types.observe(votes,registers)
        val sampleIds = if (req.separateSamples) distinctSamples(votes) else votes.mapValues { (_,ids) ->
            ids.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
        }
        val ids = previous?.takeIf { it.contentEquals(resolution.ids) } ?: resolution.ids
        previous = ids
        val counts = mutableMapOf<Int,Int>()
        for (id in ids) if (id >= 0) counts[id] = (counts[id] ?: 0)+1
        req.memory.restore(resolution.turns)
        return RoleSnapshot(ids,counts,resolution.turns,req.memory,types.types,sampleIds,samples.toMap(),
            references.toMap(),candidates.toMap(),compared.toMap(),revision)
    }
}

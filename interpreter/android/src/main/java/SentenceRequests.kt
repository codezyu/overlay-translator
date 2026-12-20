package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject

// A shared display name is insufficient. Keep independently selected
// configurations and per-model reasoning settings isolated.
internal fun DubbingOptions.pairAnalysis(): Boolean {
    if (split != AnalysisMode.GO || tone != AnalysisMode.GO ||
        sentenceId.isBlank() || sentenceId != toneId ||
        routes.id(PromptTask.SPLIT) != routes.id(PromptTask.TONE)) return false
    val a = account(PromptTask.SPLIT)
    val b = account(PromptTask.TONE)
    return a.key == b.key && requestEffort(PromptTask.SPLIT,sentenceId) == requestEffort(PromptTask.TONE,toneId)
}

internal data class SentenceResult(val lines: List<Cue>, val toned: List<Cue>? = null,
                                   val valid: Boolean = true, val known: Map<Int,Reading> = emptyMap()) {
    // Overlapping analysis may finish before an earlier pronunciation is
    // committed. Keep its punctuation, timing and tone.
    fun withSpeech(rows: List<RenderedCue>): SentenceResult {
        require(rows.size == lines.size)
        fun replace(source: List<Cue>) = source.mapIndexed { i,c ->
            val row = rows[i]
            require(c.text.startsWith(row.text))
            c.copy(spoken=row.spoken + c.text.removePrefix(row.text))
        }
        return copy(lines=replace(lines),toned=toned?.let(::replace))
    }

    fun missing() = lines.indices.filter { !lines[it].reading.join && it !in known }
    fun withAvailableTones() = if (known.isEmpty()) lines else
        applyTones(lines,JSONObject(),known + missing().associateWith { Reading() })
}

private const val TONE_RANGE = "tone 仅选 neutral、question、excited、serious、gentle、emphasis。按语义建议 speed 0.85 至 1.15，句后 pauseMs 0 至 600。"

internal fun DubbingOptions.sentenceInstruction(paired: Boolean): String = buildString {
    append(prompt(PromptTask.SPLIT))
    append("。按顺序列出句末编号和标点，批次末没说完不要强行断句。continues 表示首条是否接续 before 最后一句。只用中文标点或空串。")
    append("end 必须是 cues 中的 id，严格递增。每个 id 最多一项，一条有多句只标最后的句末，已有标点时 punct 为空串。")
    if (paired) {
        append("mustEnd=true 的编号必须返回。")
        append(prompt(PromptTask.TONE))
        append("。每个句末同时返回语气、语速和停顿。")
        append(TONE_RANGE)
        append("""格式 {"continues":false,"sentences":[{"end":1,"punct":"？","tone":"question","speed":0.95,"pauseMs":180}]}。""")
    } else append("""格式 {"continues":false,"sentences":[{"end":1,"punct":"？"}]}。""")
}

// The model may annotate several clauses inside one cue. Only its final
// boundary can be attached to the cue's end time. Never reorder the cues.
private fun sentenceEnds(entries: JSONArray, count: Int): JSONArray {
    val ends = JSONArray()
    var previous = -1
    for (n in 0 until entries.length()) {
        val entry = entries.getJSONObject(n)
        val i = entry.getInt("end")
        require(i in 0 until count && i >= previous && entry.getDouble("end") == i.toDouble())
        val mark = when (val p = entry.optString("punct","").trim()) {
            "...", "……" -> "…"
            "." -> "。"
            "?" -> "？"
            "!" -> "！"
            "," -> "，"
            ";" -> "；"
            ":" -> "："
            else -> p
        }
        val index = if (i == previous) ends.length()-1 else ends.length()
        ends.put(index,JSONObject().put("end",i).put("punct",mark))
        previous = i
    }
    return ends
}

internal fun decodeSentences(lines: List<Cue>, result: JSONObject, open: Boolean, paired: Boolean): SentenceResult {
    val entries = result.getJSONArray("sentences")
    val ends = sentenceEnds(entries,lines.size)
    val plan = sentencePlan(lines,ends,open).mapIndexed { n,cue ->
        if (n == 0) cue.copy(reading=cue.reading.copy(continues=result.opt("continues") as? Boolean)) else cue
    }
    if (!paired) return SentenceResult(plan)
    val known = mutableMapOf<Int,Reading>()
    for (i in 0 until entries.length()) {
        val entry = entries.getJSONObject(i)
        val index = entry.getInt("end")
        // A previous clause's tone must not leak into a missing final hint.
        try { known[index] = toneHint(entry) }
        catch (_: Exception) { known.remove(index) }
    }
    // The final, unfinished phrase has no sentence-end hint yet.
    if (plan.lastOrNull()?.reading?.openEnd == true)
        known[plan.lastIndex] = Reading()
    val decoded = SentenceResult(plan,known=known)
    return if (decoded.missing().isEmpty()) decoded.copy(toned=applyTones(plan,JSONObject(),known)) else decoded
}

internal fun translatedLines(source: List<Cue>, rows: List<RenderedCue>): List<Cue> {
    return alignedOriginal(source,rows).mapIndexed { n,c -> c.copy(text=rows[n].text,spoken=rows[n].spoken) }
}

internal class SentenceRequests(private val options: DubbingOptions, private val session: String,
                                private val metrics: RunMetrics, private val total: Int,
                                private val cancelled: () -> Boolean) {
    private val paired = options.pairAnalysis()
    private val instruction by lazy { options.sentenceInstruction(paired) }

    private fun request(index: Int, task: PromptTask, label: String, model: String, prompt: String,
                        input: String, stale: () -> Boolean): JSONObject {
        if (stale()) throw TaskCancelled()
        val api = DubbingApi(options,session,stale)
        var usage: ModelUsage? = null
        api.onUsage = { usage = it }
        return try {
            metrics.analysis.measure(index+1,total,usage={ usage },task=label) {
                api.analyze(model,prompt,input,task).also { if (stale()) throw TaskCancelled() }
            }
        } catch (e: Exception) {
            if (e is TaskCancelled || stale()) throw TaskCancelled()
            JSONObject()
        }
    }

    fun split(index: Int, lines: List<Cue>, before: List<String>, after: List<String>,
              stale: () -> Boolean = cancelled): SentenceResult {
        val result = request(index,PromptTask.SPLIT,if (paired) "断句与语气" else "断句",
            options.sentenceId,instruction,analysisInput(lines,before,after,includeEnds = !paired),stale)
        return try { decodeSentences(lines,result,index < total-1,paired) }
        catch (_: Exception) { SentenceResult(sentencePlan(lines),valid=false) }
    }

    fun tone(index: Int, decoded: SentenceResult, before: List<String>, after: List<String>): List<Cue>? {
        val plan = decoded.lines
        val target = if (decoded.known.isEmpty()) "每个 end=true 的句末编号返回一项"
            else "只补句末编号 ${decoded.missing()}，每个编号返回一项。其余条目只作上下文，不要重复输出"
        val prompt = options.prompt(PromptTask.TONE) +
            """。$target。${TONE_RANGE}格式 {"1":{"tone":"question","speed":0.95,"pauseMs":180}}。"""
        val result = request(index,PromptTask.TONE,"语气",options.toneId,prompt,
            analysisInput(plan,before,after),cancelled)
        return try { applyTones(plan,result,decoded.known) } catch (_: Exception) { null }
    }

    // Both inputs are validated translations. Never look into the mutable
    // timeline, voice roster or file cache from a network worker.
    fun follow(index: Int, lines: List<Cue>, after: List<String>, allowed: () -> Boolean): GoFollow<GoReply> =
        { previous,current,discarded ->
            val stale = { discarded() || cancelled() }
            if (stale()) throw TaskCancelled()
            if (previous.retried || current.retried || !allowed()) current
            else {
                val before = previous.rows.takeLast(4).map { it.text }
                val analysis = split(index,translatedLines(lines,current.rows),before,after,stale)
                current.copy(analysis=analysis)
            }
        }
}

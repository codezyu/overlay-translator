package app.interpreter.bili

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
                                   val valid: Boolean = true)

private const val TONE_RANGE = "tone 仅选 neutral、question、excited、serious、gentle、emphasis。按语义建议 speed 0.85 至 1.15，句后 pauseMs 0 至 600。"

internal fun DubbingOptions.sentenceInstruction(paired: Boolean): String = buildString {
    append(prompt(PromptTask.SPLIT))
    append("。按顺序列出句末编号和标点，批次末没说完不要强行断句。continues 表示首条是否接续 before 最后一句。只用中文标点或空串。")
    if (paired) {
        append(prompt(PromptTask.TONE))
        append("。每个句末同时返回语气、语速和停顿。")
        append(TONE_RANGE)
        append("""格式 {"continues":false,"sentences":[{"end":1,"punct":"？","tone":"question","speed":0.95,"pauseMs":180}]}。""")
    } else append("""格式 {"continues":false,"sentences":[{"end":1,"punct":"？"}]}。""")
}

// Keep validated sentence boundaries if only the tone fields are missing.
// The caller can ask for the missing stage without retranslating any text.
internal fun decodeSentences(lines: List<Cue>, result: JSONObject, open: Boolean, paired: Boolean): SentenceResult {
    val ends = result.getJSONArray("sentences")
    val plan = sentencePlan(lines,ends,open).mapIndexed { n,cue ->
        if (n == 0) cue.copy(reading=cue.reading.copy(continues=result.opt("continues") as? Boolean)) else cue
    }
    if (!paired) return SentenceResult(plan)
    val values = JSONObject()
    for (i in 0 until ends.length()) {
        val entry = ends.getJSONObject(i)
        values.put(entry.getInt("end").toString(),entry)
    }
    // The final, unfinished phrase has no sentence-end hint yet.
    if (plan.lastOrNull()?.reading?.openEnd == true)
        values.put(plan.lastIndex.toString(),JSONObject().put("tone","neutral").put("speed",1.0).put("pauseMs",0))
    return SentenceResult(plan,try { applyTones(plan,values) } catch (_: Exception) { null })
}

internal fun translatedLines(source: List<Cue>, rows: List<RenderedCue>): List<Cue> {
    check(source.size == rows.size)
    return source.mapIndexed { n,c -> c.copy(text=rows[n].text,spoken=rows[n].spoken) }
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

    fun tone(index: Int, plan: List<Cue>, before: List<String>, after: List<String>): List<Cue>? {
        val prompt = options.prompt(PromptTask.TONE) +
            """。每个 end=true 的句末编号返回一项。${TONE_RANGE}格式 {"1":{"tone":"question","speed":0.95,"pauseMs":180}}。"""
        val result = request(index,PromptTask.TONE,"语气",options.toneId,prompt,
            analysisInput(plan,before,after),cancelled)
        return try { applyTones(plan,result) } catch (_: Exception) { null }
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

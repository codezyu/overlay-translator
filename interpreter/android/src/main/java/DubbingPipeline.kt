package app.interpreter.bili

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

const val WINDOW_MS = 60000L

fun digestKey(value: String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

// A seek changes priority, never the set of published minutes.
fun nextMinute(done: BooleanArray, position: Long): Int {
    val target = (position.coerceAtLeast(0) / WINDOW_MS).toInt().coerceAtMost(done.lastIndex)
    for (i in target..minOf(target + 1, done.lastIndex)) if (!done[i]) return i
    return done.indexOfFirst { !it }
}

// Only an explicitly unfinished tail can delay playback. Preserve every
// original interval and never hold beyond the next available window.
fun unfinishedFrom(lines: List<Cue>): Int {
    if (lines.lastOrNull()?.reading?.openEnd != true) return lines.size
    var i = lines.lastIndex
    while (i > 0 && lines[i-1].reading.join && lines.size-i < 4) i--
    return i
}

class ScriptTimeline(val duration: Long, val chinese: ChineseScript? = null) {
    val count = ((duration + WINDOW_MS - 1) / WINDOW_MS).toInt()
    private val minutes = mutableMapOf<Int,List<Cue>>()
    private var anchor = -1
    private var limit = -1
    private var snapshot: Track? = null
    val complete get() = minutes.size == count
    fun publish(i: Int, lines: List<Cue>) {
        require(i in 0 until count)
        minutes[i]?.let { old ->
            val keep = unfinishedFrom(old)
            require(keep < old.size && i+1 !in minutes && old.take(keep) == lines.take(keep))
            snapshot = null
        }
        minutes[i] = lines
        chinese?.publish(i,lines)
    }
    private fun visible(i: Int): List<Cue> {
        val lines = minutes.getValue(i)
        return if (i == count-1 || i+1 in minutes) lines else lines.take(unfinishedFrom(lines))
    }
    fun ready(ms: Long): Boolean {
        if (chinese != null) return true
        val i = minute(ms)
        val lines = minutes[i] ?: return false
        if (i == count-1 || i+1 in minutes) return true
        return lines.getOrNull(unfinishedFrom(lines))?.let { ms < it.start } ?: true
    }
    private fun minute(ms: Long) = (ms.coerceAtLeast(0) / WINDOW_MS).toInt().coerceAtMost(count-1)
    fun view(ms: Long): Track? {
        chinese?.let { return it.view() }
        val i = minute(ms)
        if (i !in minutes) return null
        if (i < anchor || i > limit || anchor < 0) {
            anchor = i
            limit = i
            snapshot = null
        }
        val before = limit
        while (limit in minutes) limit++
        if (before != limit || snapshot == null) {
            val cues = (anchor until limit).flatMap { visible(it) }
            snapshot = Track("中文配音", LongArray(cues.size * 2) { n ->
                if (n % 2 == 0) cues[n/2].start else cues[n/2].end
            }, cues.map { it.text }, cues.map { it.reading }, cues.map { it.spoken })
        }
        return snapshot
    }
}

private class ScriptStore(private val dir: File) {
    init { dir.mkdirs() }
    fun read(key: String, requireReadings: Boolean = false): List<Cue>? = runCatching {
        val json = AtomicFile(File(dir,"$key.json")).readFully().decodeToString()
        val envelope = JSONObject(json)
        val data = envelope.getString("data")
        check(envelope.getString("hash") == digestKey(data))
        val array = JSONArray(data)
        List(array.length()) { i ->
            val row = array.getJSONArray(i)
            if (requireReadings && row.length() < 8 && row.getString(2).any { it in 'a'..'z' || it in 'A'..'Z' })
                return@runCatching null
            Cue(row.getLong(0),row.getLong(1),row.getString(2),
                Reading(row.optBoolean(3,false), row.optString(4,"neutral"),
                    row.optDouble(5,1.0),row.optInt(6,0),row.optBoolean(8,false),row.opt(9) as? Boolean),row.optString(7,row.getString(2))).also {
                require(it.start >= 0 && it.end > it.start && it.text.isNotBlank())
            }
        }
    }.getOrNull()

    fun save(key: String, lines: List<Cue>): List<Cue> {
        val rows = JSONArray()
        lines.forEach {
            val r = it.reading
            rows.put(JSONArray().put(it.start).put(it.end).put(it.text)
                .put(r.join).put(r.tone).put(r.speed).put(r.pause).put(it.spoken).put(r.openEnd).put(r.continues ?: JSONObject.NULL))
        }
        val data = rows.toString()
        val bytes = JSONObject().put("hash",digestKey(data)).put("data",data).toString().toByteArray()
        val file = AtomicFile(File(dir,"$key.json"))
        val out = file.startWrite()
        try { out.write(bytes); file.finishWrite(out) }
        catch (e: Throwable) { file.failWrite(out); throw e }
        return lines
    }
}

class DubbingPipeline(
    private val context: Context, private val clip: Clip, private val cookie: String?,
    private val options: DubbingOptions, private val cancelled: () -> Boolean,
    private val position: () -> Long, private val status: (String) -> Unit,
    private val originalReady: (List<Cue>) -> Unit,
    private val publish: (Int,List<Cue>) -> Unit
) {
    fun run(source: SubtitleInput?, duration: Long) {
        val api = DubbingApi(options,GoSession.forClip(context,clip),cancelled)
        val book = ReadingBook(context)
        val audio = AudioSource(context,"asr-audio")
        val embeddedChinese = source?.chinese == true
        val original = source?.track?.let { t ->
            t.lines.mapIndexed { i, line -> Cue(t.bounds[i*2],t.bounds[i*2+1],line) }
        }
        val byMinute = original?.groupBy { (it.start / WINDOW_MS).toInt() }
        val identity = if (source == null) "asr-v1-${options.recognition}" else
            (if (embeddedChinese) "zh-turns-v1:" else "") + source.key + digestKey(JSONArray(original!!.map { listOf(it.start,it.end,it.text) }).toString())
        val base = File(context.filesDir,"dubbing/${clip.id}-${clip.cid}/" + digestKey("$duration:$identity"))
        val raw = ScriptStore(File(base,"source"))
        val chinese = source?.chinese ?: (options.service == TextService.OFF)
        fun stage(vararg keys: Any) = digestKey(JSONArray(keys.map { it.toString() }).toString())
        fun withPrompt(key: String, task: PromptTask, active: Boolean = true): String {
            val prompt = options.prompt(task)
            return if (active && prompt != task.standard) stage(key,task.name,prompt) else key
        }
        val translationKey = if (chinese && !options.polish) "original" else
            withPrompt(stage("v1",options.service,options.model + options.routeTag(PromptTask.TRANSLATE),options.endpoint,options.polish),
                if (chinese) PromptTask.POLISH else PromptTask.TRANSLATE)
        val splitKey = withPrompt(stage("split-v1",translationKey,options.split,
            if (options.split == AnalysisMode.GO) options.sentenceId + options.routeTag(PromptTask.SPLIT) else ""),PromptTask.SPLIT,options.split == AnalysisMode.GO)
        val outputKey = withPrompt(stage("read-v1",splitKey,options.tone,
            if (options.tone == AnalysisMode.GO) options.toneId + options.routeTag(PromptTask.TONE) else ""),PromptTask.TONE,options.tone == AnalysisMode.GO)
        val translations = ScriptStore(File(base,translationKey))
        val sentences = ScriptStore(File(base,splitKey))
        val script = if (!options.analyzing) translations else ScriptStore(File(base,outputKey))
        fun ScriptStore.checked(key: String) = read(key,options.service == TextService.GO && (!chinese || options.polish))?.takeUnless { cues ->
            englishScript(cues.map { it.text })
        }
        val review = source == null && options.reviewEnabled
        val fixes = ScriptStore(File(base,"reviewed"))
        val alternateMode = if (options.recognition == Recognition.SENSE) Recognition.WHISPER else Recognition.SENSE
        val other by lazy {
            val alternateId = digestKey("$duration:asr-v1-$alternateMode")
            ScriptStore(File(base.parentFile,"$alternateId/source"))
        }
        val alternateAvailable by lazy {
            SpeakerModelStore(context).installedDir(if (alternateMode == Recognition.SENSE) AsrModels.sense else AsrModels.whisper) != null
        }
        val suffix = mutableMapOf<Int,String>()
        fun key(i: Int) = "m$i" + suffix[i].orEmpty()
        fun reviewSuffix(lines: List<Cue>) = "-" + stage("review-v1",options.reviewId + options.routeTag(PromptTask.REVIEW),options.prompt(PromptTask.REVIEW),
            alternateMode,alternateAvailable,lines.map { listOf(it.start,it.end,it.text) })
        var degraded = false
        fun optionalAnalysis(purpose: PromptTask, model: String, task: String, input: String): JSONObject =
            try { api.analyze(model,task,input,purpose) }
            catch (e: Exception) {
                if (cancelled() || e is TaskCancelled) throw TaskCancelled()
                degraded = true
                JSONObject()
            }
        var reviewFallback = false
        var reviewedCount = 0
        val done = BooleanArray(((duration + WINDOW_MS - 1) / WINDOW_MS).toInt())
        var finished = 0
        val prefs = context.getSharedPreferences("narration",Context.MODE_PRIVATE)
        fun castSettings() = CastConfig.decode(prefs.getString("cast-v1-${clip.id}-${clip.cid}",prefs.getString("cast-default",null)))
            .takeIf { options.service == TextService.GO && (!chinese || options.polish) &&
                prefs.getBoolean("multi_speaker_enabled",true) && it.mode != CastMode.LOCAL &&
                it.max > 1 && options.sharesTranslation(PromptTask.CAST) &&
                it.model.ifBlank { options.account(PromptTask.CAST).model } == options.model }
        val tails = mutableMapOf<Int,List<String>>()
        val pending = mutableMapOf<Int,Pair<List<Cue>,List<Cue>>>()
        fun reviseTail(i: Int, count: Int, results: List<RenderedCue>) {
            val old = pending.remove(i)?.first ?: return
            val revised = old.dropLast(count) + old.takeLast(count).mapIndexed { n,c ->
                val result = results[n]
                val mark = result.punct.takeIf { result.end == true && it in listOf("。","？","！","；","，") &&
                    result.text.last() !in "。！？；，" }.orEmpty()
                c.copy(text=result.text+mark,spoken=result.spoken+mark,reading=c.reading.copy(
                    join=n < count-1 && result.end == false,openEnd=n == count-1 && result.end == false))
            }
            val turns = if (embeddedChinese) revised else revised.flatMap(::dialogueTurns)
            // A retranslation may split the last ASR interval differently. Do
            // not rewrite a part that is already visible or was already heard.
            val prior = if (embeddedChinese) old else old.flatMap(::dialogueTurns)
            val keep = unfinishedFrom(prior)
            if (keep == prior.size || prior.take(keep) != turns.take(keep)) return
            script.save(key(i),revised)
            publish(i,turns)
            originalReady(turns)
        }
        fun accept(i: Int, lines: List<Cue>, sourceLines: List<Cue>?,
                   cfg: CastConfig? = null, batchResults: List<RenderedCue> = emptyList()) {
            if (options.service == TextService.GO && options.textKey.isNotBlank())
                book.offer(lines,api,options.model,cancelled)
            val turns = if (embeddedChinese) lines else lines.flatMap(::dialogueTurns)
            val castLines = if (turns.size != lines.size) turns else sourceLines ?: lines
            if (cfg != null && batchResults.size == lines.size && lines.indices.all {
                    batchResults[it].cast.size == dialogueTurns(lines[it]).size }) {
                val roles = batchResults.flatMap { it.cast }
                val dir = File(context.cacheDir,"speaker-text")
                castLines.chunked(32).forEachIndexed { n, group ->
                    val start = n*32
                    val data = jointRoles(group,roles.subList(start,start+group.size),cfg.max)
                    if (data != null) runCatching {
                        CastRoster(context,clip,cfg).learn(readHints(data,group,cfg.max),group)
                        dir.mkdirs()
                        jointCastFile(dir,"${clip.id}-${clip.cid}",cfg,options,group).writeText(data.toString())
                    }
                }
            }
            tails[i] = turns.takeLast(4).map { it.text }
            val cut = unfinishedFrom(lines)
            if (cut < lines.size && i < done.lastIndex && !done[i+1] && sourceLines?.size == lines.size)
                pending[i] = lines to sourceLines.drop(cut)
            pending.remove(i-1)
            originalReady(castLines)
            done[i] = true
            finished++
            publish(i,turns)
            status("已分析 $finished / ${done.size} 段 · 每段约 1 分钟")
        }
        val file by lazy {
            audio.cleanup(clip.cid)
            audio.prepare(clip,cookie,{ message, percent -> status(message + (percent?.let { " $it%" } ?: "")) },cancelled)
        }
        var input: SpeechInput? = null
        try {
            for (i in done.indices) {
                if (cancelled()) throw TaskCancelled()
                var cachedSource = byMinute?.get(i) ?: raw.read("m$i")
                if (review) {
                    val originalLines = cachedSource ?: continue
                    if (suspectedLoops(originalLines).isNotEmpty()) {
                        suffix[i] = reviewSuffix(originalLines)
                        cachedSource = fixes.read(key(i)) ?: continue
                    }
                }
                script.checked(key(i))?.let {
                    accept(i,it,cachedSource)
                }
            }
            while (finished < done.size) {
                if (cancelled()) throw TaskCancelled()
                val now = position()
                val current = (now / WINDOW_MS).toInt().coerceIn(done.indices)
                val i = if (current in pending && !done[current+1]) current+1 else nextMinute(done,now)
                val start = i * WINDOW_MS
                val end = minOf(start + WINDOW_MS,duration)
                val rawLines = raw.read("m$i") ?: run {
                    val cues = if (byMinute != null) byMinute[i].orEmpty() else {
                        if (input == null) input = SpeechInput(context,options.recognition,api)
                        val pcm = audio.decode(file,start,end,cancelled)
                        status("识别人声 · 第 ${i+1} / ${done.size} 段")
                        input!!.scan(pcm,cancelled) { a,b,recognize ->
                            val key = "u$a-$b"
                            raw.read(key)?.singleOrNull()?.text ?: recognize().also {
                                if (it.isNotBlank()) raw.save(key,listOf(Cue(a,b,it)))
                            }
                        }
                    }
                    raw.save("m$i",cues)
                }
                if (cancelled()) throw TaskCancelled()
                val suspect = if (review) suspectedLoops(rawLines) else emptyList()
                val lines = if (suspect.isEmpty()) rawLines else {
                    suffix[i] = reviewSuffix(rawLines)
                    fixes.read(key(i)) ?: run {
                        status("复核重复人声 · 第 ${i+1} 段 · ${suspect.size} 条")
                        val otherLines = other.read("m$i").orEmpty()
                        var backup: SpeechInput? = null
                        val items = try {
                            suspect.map { item ->
                                if (cancelled()) throw TaskCancelled()
                                val cue = rawLines[item.index]
                                val token = "u${cue.start}-${cue.end}"
                                val alternate = otherLines.firstOrNull { it.start == cue.start && it.end == cue.end }?.text
                                    ?: other.read(token)?.singleOrNull()?.text
                                    ?: if (alternateAvailable) runCatching {
                                        if (backup == null) backup = SpeechInput(context,alternateMode,api)
                                        val pcm = audio.decode(file,cue.start,cue.end,cancelled)
                                        backup!!.recognizeClip(pcm).also {
                                            if (it.isNotBlank()) other.save(token,listOf(Cue(cue.start,cue.end,it)))
                                        }
                                    }.getOrNull() else null
                                val candidate = alternate?.takeIf {
                                    it.isNotBlank() && it != item.original && collapseLoops(it,false) == it
                                }?.let { collapseLoops(it) }
                                item.copy(alternate=candidate?.takeIf { it != item.clean })
                            }
                        } finally { backup?.close() }
                        if (cancelled()) throw TaskCancelled()
                        val response = runCatching {
                            val answer = api.analyze(options.reviewId,options.prompt(PromptTask.REVIEW) +
                                """每条按 i 选择 original 原文、clean 去重版或 alternate 另一份转写（仅在提供时可用）。输出如 {"2":"alternate","5":"clean"}。不要改写或翻译。""",
                                reviewInput(rawLines,items),PromptTask.REVIEW)
                            applyReview(rawLines,items,answer)
                        }
                        if (cancelled()) throw TaskCancelled()
                        reviewedCount += items.size
                        response.getOrNull()?.let { fixes.save(key(i),it) } ?: run {
                            reviewFallback = true
                            val fallback = applyReview(rawLines,items,null)
                            suffix[i] = "-fallback-" + stage(fallback.map { it.text })
                            fallback
                        }
                    }
                }
                check(!chinese || !englishScript(lines.map { it.text }) || options.service != TextService.OFF) {
                    "已识别出英文，请在「字幕与翻译选项」中选择翻译服务并重新打开"
                }
                status(if (chinese) "处理中文字幕 · 第 ${i+1} 段" else "正在翻译为中文 · ${options.service.label} · 第 ${i+1} 段")
                val previous = tails[i-1] ?: (byMinute?.get(i-1) ?: raw.read("m${i-1}")).orEmpty().takeLast(4).map { it.text }
                val following = (byMinute?.get(i+1) ?: raw.read("m${i+1}")).orEmpty().take(4).map { it.text }
                val joint = options.combineSplit(chinese)
                val cast = if (embeddedChinese) null else castSettings()
                val boundaries = mutableListOf<RenderedCue>()
                val translated = translations.checked(key(i)) ?: run {
                    val output = mutableListOf<Cue>()
                    var offset = 0
                    while (offset < lines.size) {
                        if (cancelled()) throw TaskCancelled()
                        val carry = if (offset == 0 && joint) pending[i-1]?.second.orEmpty() else emptyList()
                        val tail = minOf(lines.size,offset+24-carry.size)
                        val group = carry + lines.subList(offset,tail)
                        val before = previous.dropLast(carry.size) + output.takeLast(4).map { it.text }
                        val after = lines.subList(tail,minOf(lines.size,tail+4)).map { it.text } + following
                        val batchKey = "part-$i-$offset-$tail" + suffix[i].orEmpty()
                        val cached = if (carry.isEmpty() && !joint) translations.checked(batchKey) else null
                        if (cached != null) { output.addAll(cached); offset = tail; continue }
                        if (carry.isNotEmpty()) status("衔接上段未完句 · 第 ${i+1} 段")
                        else if (cast != null) status("批量翻译${if (joint) "、断句" else ""}与分角色 · 第 ${i+1} 段")
                        else if (joint) status(if (embeddedChinese) "中文字幕 · 补标点与断句 · 第 ${i+1} 段" else "翻译与断句 · 同一次请求 · 第 ${i+1} 段")
                        val gaps = group.mapIndexed { n,c -> (group.getOrNull(n+1) ?: lines.getOrNull(tail))?.let { it.start-c.end } ?: 0L }
                        val identified = cast?.copy(names=CastRoster(context,clip,cast).read(),
                            background=CastRoster(context,clip,cast).contextFor(clip.title))
                        val texts = api.translate(group.map { it.text },chinese,before,after,gaps,identified)
                        if (cancelled()) throw TaskCancelled()
                        if (carry.isNotEmpty() && texts.take(carry.size).all { it.end != null })
                            reviseTail(i-1,carry.size,texts)
                        val fresh = texts.drop(carry.size)
                        var take = fresh.size
                        if (joint && tail < lines.size) {
                            while (take > 1 && fresh.size-take < 4 && fresh[take-1].end == false) take--
                        }
                        val accepted = fresh.take(take)
                        if (joint || cast != null) boundaries.addAll(accepted)
                        val rows = accepted.mapIndexed { n,r -> lines[offset+n].copy(text=r.text,spoken=r.spoken) }
                        output.addAll(if (joint) rows else translations.save(batchKey,rows))
                        offset += take
                    }
                    translations.save(key(i),output)
                }
                if (!options.analyzing || translated.isEmpty()) {
                    accept(i,if (options.analyzing) script.save(key(i),translated) else translated,lines,cast,boundaries)
                    continue
                }
                val before = translations.checked(key(i-1))?.takeLast(4)?.map { it.text } ?: previous
                var valid = true
                val planned = sentences.checked(key(i)) ?: when (options.split) {
                    AnalysisMode.OFF -> translated
                    AnalysisMode.RULE -> sentencePlan(translated)
                    AnalysisMode.GO -> (if (joint) combinedPlan(translated,boundaries,i < done.lastIndex) else null) ?: run {
                        status("正在断句 · 第 ${i+1} 段")
                        val result = optionalAnalysis(PromptTask.SPLIT,options.sentenceId,
                            """${options.prompt(PromptTask.SPLIT)}。按顺序列出句末编号和标点，批次末没说完不要强行断句。continues 表示首条是否接续 before 最后一句。格式 {"continues":false,"sentences":[{"end":1,"punct":"？"}]}。只用中文标点或空串。""",
                            analysisInput(translated,before,following))
                        try {
                            sentencePlan(translated,result.getJSONArray("sentences"),i < done.lastIndex).mapIndexed { n,cue ->
                                if (n == 0) cue.copy(reading=cue.reading.copy(continues=result.opt("continues") as? Boolean)) else cue
                            }
                        }
                        catch (_: Exception) { valid = false; sentencePlan(translated) }
                    }
                }.also { if (valid) sentences.save(key(i),it) }
                val output = if (options.tone == AnalysisMode.GO) {
                    status("正在分析语气和停顿 · 第 ${i+1} 段")
                    val result = optionalAnalysis(PromptTask.TONE,options.toneId,
                        """${options.prompt(PromptTask.TONE)}。每个 end=true 的句末编号返回一项。tone 仅选 neutral、question、excited、serious、gentle、emphasis。按语义建议 speed 0.85 至 1.15，句后 pauseMs 0 至 600。格式 {"1":{"tone":"question","speed":0.95,"pauseMs":180}}。""",
                        analysisInput(planned,before,following))
                    try { applyTones(planned,result) }
                    catch (_: Exception) { valid = false; planned }
                } else planned
                if (valid) script.save(key(i),output) else degraded = true
                accept(i,output,lines,cast,boundaries)
            }
            status(when {
                reviewFallback -> "部分纠错请求失败，已用本地候选，重新打开可重试"
                degraded -> "部分断句或语气分析不可用，已用规则或默认语气，重开可重试"
                reviewedCount > 0 -> "配音脚本已保存 · 已复核 $reviewedCount 条疑似重复"
                else -> "配音脚本已保存 · ${done.size} 段"
            })
        } finally { input?.close() }
    }
}

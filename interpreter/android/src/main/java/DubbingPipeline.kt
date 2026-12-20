package app.interpreter.bili

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray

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

class ScriptTimeline(val duration: Long, val chinese: ChineseScript? = null, private val slot: Long = WINDOW_MS) {
    val count = ((duration + slot - 1) / slot).toInt()
    private val minutes = mutableMapOf<Int,List<Cue>>()
    private var anchor = -1
    private var limit = -1
    private var snapshot: Track? = null
    private var provisional = -1
    private val deferred = mutableMapOf<Int,Long>()
    val complete get() = minutes.size == count && provisional < 0
    internal val completedSlots get() = minutes.size - if (provisional >= 0) 1 else 0

    // There is no placeholder subtitle or audio job for held source text.
    // Readiness ends at its actual start until the next packet arrives.
    fun defer(i: Int, start: Long) {
        if (i in 0 until count-1) deferred[i] = start
    }

    // Only a separate tone request can use this path. Text, timing and sentence
    // boundaries are final, so no utterance has to be generated a second time.
    fun preview(i: Int, lines: List<Cue>) {
        if (chinese != null || provisional >= 0 || i !in 0 until count || i in minutes) return
        provisional = i
        minutes[i] = lines
        snapshot = null
    }
    fun discardPreview() {
        if (provisional < 0) return
        minutes.remove(provisional)
        provisional = -1
        anchor = -1
        limit = -1
        snapshot = null
    }
    fun publish(i: Int, lines: List<Cue>) {
        require(i in 0 until count)
        minutes[i]?.let { old ->
            if (provisional == i) {
                provisional = -1
                require(old.size == lines.size && old.indices.all { n ->
                    val a = old[n]
                    val b = lines[n]
                    a.start == b.start && a.end == b.end && a.text == b.text && a.spoken == b.spoken &&
                        a.reading.sameBoundary(b.reading)
                })
            } else {
                val keep = unfinishedFrom(old)
                require(keep < old.size && i+1 !in minutes && old.take(keep) == lines.take(keep))
            }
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
        if (ms >= (deferred[i] ?: Long.MAX_VALUE)) return false
        return lines.getOrNull(unfinishedFrom(lines))?.let { ms < it.start } ?: true
    }
    private fun minute(ms: Long) = (ms.coerceAtLeast(0) / slot).toInt().coerceAtMost(count-1)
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

class DubbingPipeline(
    private val context: Context, private val clip: Clip, private val audio: AnalysisAudio,
    private val options: DubbingOptions, private val cancelled: () -> Boolean,
    private val position: () -> Long, private val status: (String) -> Unit,
    private val originalReady: (List<Cue>) -> Unit,
    private val publish: (Int,List<Cue>) -> Unit,
    private val preview: (Int,List<Cue>) -> Unit,
    private val paused: () -> Boolean = { false },
    private val speed: () -> Double = { 1.0 },
    private val seek: () -> Int = { 0 },
    private val resources: ResourceScheduler = ResourceScheduler(),
    private val voiceEnabled: () -> Boolean = { true },
    private val metrics: RunMetrics = RunMetrics { android.os.SystemClock.elapsedRealtime() },
    private val defer: (Int,Long) -> Unit = { _,_ -> }
) {
    fun run(source: SubtitleInput?, duration: Long) {
        val sessionId = GoSession.forClip(context,clip)
        val api = DubbingApi(options,sessionId,cancelled)
        val book = ReadingBook(context)
        val pronunciations = SpokenTerms()
        val embeddedChinese = source?.chinese == true
        val slot = options.slotMs(embeddedChinese)
        fun progress(index: Int, message: String) = status(scriptActivity(index,slot,position(),message))
        val adaptive = options.service == TextService.GO && (!embeddedChinese || options.polish)
        val pacer = BatchPacer()
        val prefix = if (slot == WINDOW_MS) "m" else "h"
        fun legacy(i: Int, rows: List<Cue>?) = if (slot == WINDOW_MS) null
            else rows?.filter { it.start / slot == i.toLong() }
        val original = source?.track?.let { t ->
            t.lines.mapIndexed { i, line -> Cue(t.bounds[i*2],t.bounds[i*2+1],line) }
        }
        val byMinute = original?.groupBy { (it.start / slot).toInt() }
        val identity = if (source == null) asrIdentity(options.recognition) else
            (if (embeddedChinese) "zh-turns-v1:" else "") + source.key + digestKey(JSONArray(original!!.map { listOf(it.start,it.end,it.text) }).toString())
        val base = scriptFolder(context.filesDir,clip,duration,identity)
        val speech = TranscriptSource(context,base,audio,options.recognition,AsrProvider(api::recognize),duration,slot)
        val chinese = source?.chinese ?: (options.service == TextService.OFF)
        val semantic = adaptive && !chinese
        val feedback = if (semantic) SpeakerFeedback(context,clip) else null
        fun batch(cues: List<Cue>, before: List<String>, after: List<String>,
                  sizes: List<Int> = listOf(cues.size)): TranslationBatch {
            val cuts = if (feedback == null) emptySet() else
                semanticCuts(cues,packetBoundaries(sizes),feedback.lookup())
            return TranslationBatch(cues,before,after,cuts)
        }
        fun stage(vararg keys: Any) = digestKey(JSONArray(keys.map { it.toString() }).toString())
        fun withPrompt(key: String, task: PromptTask, active: Boolean = true): String {
            val prompt = options.prompt(task)
            return if (active && prompt != task.cacheBaseline()) stage(key,task.name,prompt) else key
        }
        val translationKey = if (chinese && !options.polish) "original" else
            withPrompt(stage(if (semantic) SEMANTIC_TRANSLATION else "v1",options.service,options.model + options.routeTag(PromptTask.TRANSLATE),options.endpoint,options.polish),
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
            val alternateId = digestKey("$duration:"+asrIdentity(alternateMode))
            ScriptStore(File(base.parentFile,"$alternateId/source"))
        }
        val alternateAvailable by lazy {
            SpeakerModelStore(context).installedDir(if (alternateMode == Recognition.SENSE) AsrModels.sense else AsrModels.whisper) != null
        }
        val suffix = mutableMapOf<Int,String>()
        val dialogueTag = mutableMapOf<Int,String>()
        fun key(i: Int) = "$prefix$i" + suffix[i].orEmpty() + dialogueTag[i].orEmpty()
        fun reviewSuffix(lines: List<Cue>) = "-" + stage("review-v1",options.reviewId + options.routeTag(PromptTask.REVIEW),options.prompt(PromptTask.REVIEW),
            alternateMode,alternateAvailable,lines.map { listOf(it.start,it.end,it.text) })
        var degraded = false
        var reviewFallback = false
        var reviewedCount = 0
        val done = BooleanArray(((duration + slot - 1) / slot).toInt())
        var finished = 0
        val prefs = context.getSharedPreferences("narration",Context.MODE_PRIVATE)
        fun castSettings() = CastConfig.decode(prefs.getString("cast-v1-${clip.id}-${clip.cid}",prefs.getString("cast-default",null)))
            .takeIf { options.service == TextService.GO && (!chinese || options.polish) &&
                prefs.getBoolean("multi_speaker_enabled",true) && it.mode != CastMode.LOCAL &&
                it.max > 1 && options.sharesTranslation(PromptTask.CAST) &&
                it.model.ifBlank { options.account(PromptTask.CAST).model } == options.model }
        val held = mutableMapOf<Int,Long>()
        val staged = mutableMapOf<Int,List<RenderedCue>>()
        val sources = mutableMapOf<Int,List<Cue>>()
        val tails = mutableMapOf<Int,List<String>>()
        val pending = mutableMapOf<Int,Pair<List<Cue>,List<Cue>>>()
        fun reviseTail(i: Int, originalTail: List<Cue>, results: List<RenderedCue>) {
            val old = pending.remove(i)?.first ?: return
            val count = results.size
            val revised = old.take(unfinishedFrom(old)) + alignedOriginal(originalTail,results).mapIndexed { n,c ->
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
            tails[i] = revised.map { it.text }
            publish(i,turns)
            originalReady(turns)
        }
        fun accept(i: Int, lines: List<Cue>, sourceLines: List<Cue>?,
                   cfg: CastConfig? = null, batchResults: List<RenderedCue> = emptyList(), restored: Boolean = false) {
            if (options.service == TextService.GO && options.textKey.isNotBlank())
                book.offer(lines,api,options.model,cancelled)
            val turns = if (embeddedChinese) lines else lines.flatMap(::dialogueTurns)
            val castLines = when {
                turns.size != lines.size || sourceLines == null -> turns
                sourceLines.size == lines.size -> sourceLines
                batchResults.isNotEmpty() -> alignedOriginal(sourceLines,batchResults)
                else -> originalForTimings(sourceLines,lines)
            }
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
            tails[i] = lines.map { it.text }
            held.remove(i-1)
            turns.getOrNull(unfinishedFrom(turns))?.let { held[i] = minOf(it.start,held[i] ?: it.start) }
            val cut = unfinishedFrom(lines)
            if (cut < lines.size && i < done.lastIndex && !done[i+1] && sourceLines != null) {
                val rest = sourceLines.dropWhile { it.start < lines[cut].start }
                if (rest.isNotEmpty()) pending[i] = lines to rest
            }
            pending.remove(i-1)
            originalReady(castLines)
            done[i] = true
            finished++
            publish(i,turns)
            val task = if (restored) "读取已有脚本" else "脚本已就绪"
            progress(i,"$task · $finished / ${done.size} 段")
        }
        fun pcm(start: Long, end: Long, epoch: Int) =
            audio.read(start,end,{ message, percent -> status(message + (percent?.let { " $it%" } ?: "")) }) {
                cancelled() || seek() != epoch
            }
        fun clock() = android.os.SystemClock.elapsedRealtime()
        fun cachedSource(i: Int): List<Cue>? {
            if (i !in done.indices) return null
            return if (byMinute != null) byMinute[i].orEmpty() else speech.cached(i)
        }
        fun recognize(i: Int, epoch: Int = seek()): List<Cue> {
            cachedSource(i)?.let { return it }
            val span = minOf(slot,duration-i*slot)
            return metrics.recognition.measure(i+1,done.size,span) {
                val began = clock()
                val cues = speech.recognize(i,{ progress(i,it) }) { cancelled() || seek() != epoch }
                pacer.measure(span,clock()-began,true)
                cues
            }
        }
        // One owner for native recognition. Queued work checks the seek generation
        // before touching the decoder, so only the active interval can delay a jump.
        val recognizer = java.util.concurrent.Executors.newSingleThreadExecutor()
        val ahead = mutableMapOf<Int,java.util.concurrent.Future<List<Cue>>>()
        val rawSources = mutableMapOf<Int,List<Cue>>()
        fun preload(i: Int, epoch: Int = seek()) {
            if (byMinute != null || i !in done.indices || done[i] || i in rawSources || i in sources || i in ahead) return
            ahead[i] = recognizer.submit<List<Cue>> {
                if (cancelled() || seek() != epoch) throw TaskCancelled()
                recognize(i,epoch)
            }
        }
        fun rawAt(i: Int): List<Cue> {
            rawSources[i]?.let { return it }
            preload(i)
            val rawLines = try { ahead.remove(i)?.get() ?: recognize(i) }
                catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
            if (cancelled()) throw TaskCancelled()
            val suspect = if (review) suspectedLoops(rawLines) else emptyList()
            val lines = if (suspect.isEmpty()) rawLines else {
                suffix[i] = reviewSuffix(rawLines)
                fixes.read(key(i)) ?: run {
                    progress(i,"复核重复人声 · 第 ${i+1} 段 · ${suspect.size} 条")
                    val otherLines = (other.read("$prefix$i") ?: if (slot != WINDOW_MS)
                        legacy(i,other.read("m${i/2}")) else null).orEmpty()
                    var backup: SpeechInput? = null
                    val items = try {
                        suspect.map { item ->
                            if (cancelled()) throw TaskCancelled()
                            val cue = rawLines[item.index]
                            val token = "u${cue.start}-${cue.end}"
                            val alternate = otherLines.firstOrNull { it.start == cue.start && it.end == cue.end }?.text
                                ?: other.read(token)?.singleOrNull()?.text
                                ?: if (alternateAvailable) runCatching {
                                    if (backup == null) backup = SpeechInput(context,alternateMode,AsrProvider(api::recognize))
                                    val pcm = pcm(cue.start,cue.end,seek())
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
            rawSources[i] = lines
            return lines
        }
        fun rawIfAvailable(i: Int): List<Cue>? {
            if (i !in done.indices) return null
            rawSources[i]?.let { return it }
            val queued = ahead[i]
            val rows = if (queued == null) cachedSource(i) ?: return null
                else if (queued.isDone) runCatching { queued.get() }.getOrNull() ?: return null else return null
            val raw = if (review && suspectedLoops(rows).isNotEmpty()) {
                suffix[i] = reviewSuffix(rows)
                fixes.read(key(i)) ?: return null
            } else rows
            rawSources[i] = raw
            ahead.remove(i)
            return raw
        }
        val dialogue = if (semantic) StreamingDialogue(slot,done.size,source == null) else null
        fun prepare(i: Int, raw: List<Cue>, previous: List<Cue>): List<Cue> {
            sources[i]?.let { return it }
            val lines = if (dialogue == null) raw else {
                val packet = dialogue.packet(i,raw,previous,requireNotNull(feedback).lookup())
                packet.tail.firstOrNull()?.let {
                    held[i] = it.start
                    defer(i,it.start)
                }
                if (packet.ready != raw) {
                    // Reuse translations unaffected by a changed boundary.
                    dialogueTag[i] = "-flow-" + stage(packet.ready.map { listOf(it.start,it.end,it.text) })
                }
                packet.ready
            }
            sources[i] = lines
            return lines
        }
        fun sourceAt(i: Int): List<Cue> {
            sources[i]?.let { return it }
            val raw = rawAt(i)
            val previous = if (semantic && i>0) rawAt(i-1) else emptyList()
            return prepare(i,raw,previous)
        }
        fun available(i: Int): List<Cue>? {
            sources[i]?.let { return it }
            val raw = rawIfAvailable(i) ?: return null
            val previous = if (semantic && i>0) rawIfAvailable(i-1) ?: return null else emptyList()
            return prepare(i,raw,previous)
        }
        fun contextAt(i: Int): List<Cue> = available(i).orEmpty()
        val inspected = BooleanArray(done.size)
        // Probe from the playhead on demand. Opening a long video must not
        // parse every previous translation before the first useful slot.
        fun restore(i: Int) {
            if (i !in done.indices || inspected[i] || done[i]) return
            if (cancelled()) throw TaskCancelled()
            inspected[i] = true
            val originalLines = available(i)
            if (originalLines == null && (review || semantic)) return
            val existing = script.checked(key(i)) ?: if (slot != WINDOW_MS && suffix[i] == null)
                legacy(i,script.checked("m${i/2}")) else null
            existing?.let { accept(i,it,originalLines,restored=true) }
        }
        val network = GoScriptQueue<GoReply>()
        fun newAnalysis(epoch: Int) = SentenceRequests(options,sessionId,metrics,done.size) {
            cancelled() || seek() != epoch
        }
        val paired = options.pairAnalysis()
        fun newRequests(epoch: Int) = GoScriptRequests(options,sessionId,chinese,metrics,done.size,
            { cancelled() || seek() != epoch },position,speed,::progress,::clock)
        try {
            var lastSeek = seek()
            var requests = newRequests(lastSeek)
            var analysis = newAnalysis(lastSeek)
            while (finished < done.size) {
                if (cancelled()) throw TaskCancelled()
                val epoch = seek()
                if (epoch != lastSeek) {
                    network.reset()
                    metrics.output.clear()
                    requests = newRequests(epoch)
                    analysis = newAnalysis(epoch)
                    ahead.values.forEach { it.cancel(false) }
                    ahead.clear()
                    lastSeek = epoch
                }
                val now = position().coerceIn(0L,duration)
                val current = (now / slot).toInt().coerceIn(done.indices)
                val gap = firstGap(done,current)
                val i = if (gap < done.size) gap else done.indexOfFirst { !it }
                restore(i)
                if (done[i]) continue
                restore(i-1)
                val lines = try { sourceAt(i) } catch (e: TaskCancelled) {
                    if (!cancelled() && seek() != epoch) continue
                    throw e
                }
                if (seek() != epoch) continue
                check(!chinese || !englishScript(lines.map { it.text }) || options.service != TextService.OFF) {
                    "已识别出英文，请在「字幕与翻译选项」中选择翻译服务并重新打开"
                }
                val prior = contextAt(i-1)
                val previous = tails[i-1] ?: prior.map { it.text }
                val following = contextAt(i+1).take(4).map { it.text }
                val joint = options.combineSplit(chinese)
                val cast = if (embeddedChinese) null else castSettings()
                val boundaries = mutableListOf<RenderedCue>()
                var earlyAnalysis: SentenceResult? = null
                val cached = if (i in staged) null else translations.checked(key(i))
                progress(i,when {
                    cached != null -> "读取已有译文 · 第 ${i+1} 段"
                    chinese -> "处理中文字幕 · 第 ${i+1} 段"
                    else -> "正在翻译为中文 · ${options.service.label} · 第 ${i+1} 段"
                })
                if (adaptive && cached == null && i !in staged && lines.isNotEmpty()) {
                    val scriptEnd = contiguousEnd(done,held,slot,now,duration)
                    val budget = resources.scriptBudget(pacer,now,scriptEnd,paused(),speed(),voiceEnabled(),options.waitAll)
                    val reserve = budget.reserve
                    val queued = i in network
                    val limit = if (queued) i+1 else minOf(done.size,i+maxOf(1,(budget.mediaMs/slot).toInt()))
                    var last = i
                    while (last+1 < limit && !done[last+1] && last+1 !in staged && seek() == epoch) {
                        if (cancelled()) throw TaskCancelled()
                        if (!paused() && position() - now > reserve / 3) break
                        val next = last+1
                        restore(next)
                        if (done[next]) break
                        try { sourceAt(next) } catch (e: TaskCancelled) {
                            if (!cancelled() && seek() != epoch) break
                            throw e
                        }
                        if (translations.checked(key(next)) != null) break
                        last = next
                    }
                    if (seek() != epoch) continue
                    // A queued slot already received its neighbours as context.
                    // Do not append the preceding line again when consuming it.
                    val carry = if ((joint || semantic) && !queued) pending[i-1]?.second.orEmpty() else emptyList()
                    val group = carry + (i..last).flatMap { sources.getValue(it) }
                    val previousText = if (carry.isEmpty()) tails[i-1] else pending[i-1]?.first?.let { old ->
                        old.take(unfinishedFrom(old)).map { it.text }
                    }
                    val before = contextualLines(prior.dropLast(carry.size),previousText).takeLast(24)
                    val after = contextAt(last+1).map { it.text }.take(24)
                    val request = batch(group,before,after,listOf(carry.size)+(i..last).map { sources.getValue(it).size })
                    val identified = cast?.copy(names=CastRoster(context,clip,cast).read(),
                        background=CastRoster(context,clip,cast).contextFor(clip.title))
                    val ms = minOf(duration,(last+1)*slot)-i*slot
                    val priority = !options.waitAll && !embeddedChinese
                    val firstWindow = if (priority) carry.size+lines.size else group.size
                    val action = if (carry.isNotEmpty()) "接上残句" else "批量处理"
                    val requestLabel = "Go $action ${ms/1000} 秒 · ${group.size} 条"
                    progress(i,"$requestLabel · ${budget.reserveLabel()}")
                    val single = priority && last == i && gap < done.size
                    val lanes = if (single) budget.requests else 1
                    val aheadCount = resources.recognitionAhead(maxOf(last-i+1,lanes))
                    for (next in last+1..minOf(last+aheadCount,done.lastIndex)) {
                        if (done[next] || next in staged || next in sources) break
                        preload(next,epoch)
                    }
                    val started = clock()
                    metrics.goWindowMs = ms
                    metrics.goLimit = lanes
                    requests.current = i
                    val first = requests.plan(i,request,identified,ms,scriptEnd,firstWindow,carry.size,requestLabel)
                    val expand: ((Int) -> Long?)? = if (!single || !pacer.canExpand) null else { n ->
                        resources.expansionDelay(n,clock()-started,speed())
                    }
                    // Never pay for analysis that is already cached or is part
                    // of the translation. Snapshot inputs on the script owner.
                    fun follow(next: Int): GoFollow<GoReply>? {
                        if (joint || options.split != AnalysisMode.GO || sentences.checked(key(next)) != null) return null
                        val right = contextAt(next+1).take(4).map { it.text }
                        return analysis.follow(next,sources.getValue(next),right) {
                            resources.allowMoreText(scriptEnd-position(),speed(),paused(),voiceEnabled())
                        }
                    }
                    val response = try {
                        network.receive(i,lanes,first,expand,::follow) peer@{ next ->
                            // Only the script owner may read mutable caches and build
                            // prompts. Never hold up a ready answer waiting for ASR.
                            if (next !in done.indices || done[next] || next in staged ||
                                cancelled() || seek() != epoch ||
                                !resources.allowMoreText(scriptEnd-position(),speed(),paused(),voiceEnabled())) return@peer null
                            val rawLines = contextAt(next)
                            if (rawLines.isEmpty() || review && suspectedLoops(rawLines).isNotEmpty()) return@peer null
                            val preceding = contextAt(next-1)
                            if (!parallelBoundary(preceding.lastOrNull(),rawLines.firstOrNull())) return@peer null
                            restore(next)
                            if (done[next] || translations.checked(key(next)) != null) return@peer null
                            ahead.remove(next)
                            sources[next] = rawLines
                            if (next+1 in done.indices && !done[next+1] && next+1 !in staged) preload(next+1,epoch)
                            val left = parallelContext(before,(i until next).map { sources.getValue(it) })
                            val right = contextAt(next+1).take(24).map { it.text }
                            val span = minOf(slot,duration-next*slot)
                            metrics.goLimit = maxOf(metrics.goLimit,next-i+1)
                            requests.plan(next,batch(rawLines,left,right),identified,span,scriptEnd,
                                rawLines.size,0,"Go 并行 · 第 ${next+1} 段 · ${rawLines.size} 条")
                        }
                    } catch (e: Exception) {
                        if (!cancelled() && seek() != epoch) continue
                        throw e
                    }
                    if (cancelled()) throw TaskCancelled()
                    if (seek() != epoch) continue
                    val result = response.rows.map(pronunciations::apply)
                    earlyAnalysis = response.analysis?.withSpeech(result)
                    if (result.coverage() != group.size) {
                        check(result.coverage() == firstWindow)
                        // Leave the remaining source slots in the queue. Publish
                        // the first now, then re-evaluate playback and seek state.
                        last = i
                    }
                    val delivered = minOf(duration,(last+1)*slot)-i*slot
                    check(response.carried == carry.size)
                    metrics.output.delivered(response.started,response.started+response.elapsedMs,delivered)
                    pacer.completed(ms,delivered,response.elapsedMs,response.retried)
                    val partition = partitionTranslation(result,listOf(carry.size)+(i..last).map { sources.getValue(it).size })
                    if (carry.isNotEmpty() && partition.first().all { it.end != null })
                        reviseTail(i-1,carry,partition.first())
                    for (k in i..last) staged[k] = partition[1+k-i]
                }
                val batch = staged.remove(i)
                val translated = cached ?: if (batch != null) {
                    boundaries.addAll(batch)
                    translations.save(key(i),translatedLines(lines,batch))
                } else {
                    val output = mutableListOf<Cue>()
                    for (part in lines.chunked(24)) {
                        val partKey = "part-$i-${output.size}-${output.size+part.size}" + suffix[i].orEmpty()
                        val saved = translations.checked(partKey)
                        if (saved != null) { output.addAll(saved); continue }
                        val rendered = metrics.translation.measure(i+1,done.size,part.last().end-part.first().start,part.size) {
                            api.translate(part.map { it.text },chinese,
                                (previous+output.map { it.text }).takeLast(4),
                                (lines.drop(output.size+part.size).map { it.text }+following).take(4))
                        }
                        output.addAll(translations.save(partKey,part.mapIndexed { n,c ->
                            c.copy(text=rendered[n].text,spoken=rendered[n].spoken)
                        }))
                    }
                    translations.save(key(i),output)
                }
                if (!options.analyzing || translated.isEmpty()) {
                    accept(i,if (options.analyzing) script.save(key(i),translated) else translated,lines,cast,boundaries)
                    continue
                }
                val before = translations.checked(key(i-1))?.takeLast(4)?.map { it.text } ?: previous
                val savedPlan = sentences.checked(key(i))
                val decoded = savedPlan?.let { SentenceResult(it) } ?: earlyAnalysis ?: when (options.split) {
                    AnalysisMode.OFF -> SentenceResult(translated)
                    AnalysisMode.RULE -> SentenceResult(sentencePlan(translated))
                    AnalysisMode.GO -> {
                        val plan = if (joint) combinedPlan(translated,boundaries,i < done.lastIndex) else null
                        if (plan != null) SentenceResult(plan) else try {
                            val task = if (paired) "断句与语气" else "断句"
                            progress(i,"正在分析$task · 第 ${i+1} 段")
                            analysis.split(i,translated,before,following)
                        } catch (e: TaskCancelled) {
                            if (!cancelled() && seek() != epoch) continue
                            throw e
                        }
                    }
                }
                if (seek() != epoch) continue
                if (savedPlan == null && decoded.valid) sentences.save(key(i),decoded.lines)
                val planned = decoded.lines
                var valid = decoded.valid
                val mergedTone = decoded.toned ?: if (options.combineTone(chinese)) combinedTones(planned,boundaries) else null
                val output = mergedTone ?: if (options.tone == AnalysisMode.GO && (valid || !paired)) {
                    if (!options.waitAll && !embeddedChinese && seek() == epoch &&
                        (i == current || (i == current+1 && current in held)))
                        preview(i,planned.flatMap(::dialogueTurns))
                    progress(i,"正在分析语气和停顿 · 第 ${i+1} 段")
                    try {
                        analysis.tone(i,decoded,before,following) ?: run {
                            valid = false
                            decoded.withAvailableTones()
                        }
                    } catch (e: TaskCancelled) {
                        if (!cancelled() && seek() != epoch) continue
                        throw e
                    }
                } else planned
                if (cancelled()) throw TaskCancelled()
                if (seek() != epoch) continue
                if (valid) script.save(key(i),output) else degraded = true
                accept(i,output,lines,cast,boundaries)
            }
            status(when {
                reviewFallback -> "部分纠错请求失败，已用本地候选，重新打开可重试"
                degraded -> "部分断句或语气分析不可用，已用规则或默认语气，重开可重试"
                reviewedCount > 0 -> "配音脚本已保存 · 已复核 $reviewedCount 条疑似重复"
                else -> "配音脚本已保存 · ${done.size} 段"
            })
        } finally {
            network.close()
            ahead.values.forEach { it.cancel(false) }
            recognizer.execute { speech.close() }
            recognizer.shutdown()
        }
    }
}

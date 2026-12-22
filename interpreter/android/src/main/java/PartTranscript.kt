package app.interpreter.bili

import android.os.SystemClock
import java.io.File

internal data class PartSpan(val number: Int, val cid: Long, val offset: Long, val bvid: String = "", val page: Int = 1) {
    val prefix get() = if (bvid.isEmpty()) "P$number" else "第${number}集"
}

internal fun VideoTranscript.quote(cue: Cue): SourceQuote {
    val index = parts.binarySearchBy(cue.start) { it.offset }
    val span = parts.getOrNull(if (index >= 0) index else -index-2)
    return SourceQuote(cue.start,cue.end,cue.text.take(400),span)
}

// Keep an internal monotonic timeline for context selection. Display local clocks to users.
internal class PartTranscript(private val video: BookSource) {
    private val rows = mutableListOf<Cue>()
    private val spans = mutableListOf<PartSpan>()
    private var offset = 0L
    private var remaining = video.parts.sumOf { it.clip.durationMs }

    fun append(content: VideoTranscript) {
        check(content.complete)
        val part = video.parts[spans.size]
        spans.add(PartSpan(spans.size+1,part.clip.cid,offset,
            if (video.season>0) part.clip.id else "",part.clip.title.substringBefore(" · ").removePrefix("P").toIntOrNull() ?: 1))
        content.rows.mapTo(rows) { it.copy(start=offset+it.start,end=offset+it.end) }
        remaining -= part.clip.durationMs
        offset += maxOf(1L,part.clip.durationMs,content.duration,content.rows.maxOfOrNull { it.end } ?: 0L)
    }

    fun snapshot() = VideoTranscript(rows.toList(),(if (video.season>0) "合集" else "分 P")+" 原文 ${spans.size}/${video.parts.size}",
        offset,offset+remaining,spans.size == video.parts.size,listOf(0L until offset),spans.toList())
}

internal fun readParts(video: BookSource, store: ResolvedVideo, files: File, extractor: VideoTextExtractor,
                       cookie: String?, options: QuestionOptions, refresh: Boolean, stale: ()->Boolean,
                       progress: (String)->Unit, publish: (VideoTranscript)->Unit) {
    val merged = PartTranscript(video)
    var last = 0L
    for ((index,part) in video.parts.withIndex()) {
        if (stale()) return
        val clip = part.clip
        val step = (if (video.season>0) "合集 " else "P")+"${index+1} / ${video.parts.size}"
        progress("$step · 读取字幕")
        val subs = store.subtitles(clip,cookie,refresh) { !stale() }
        val content = if (subs != null) subtitleTranscript(subs.track,clip.durationMs)
        else cachedSpeech(files,clip,options.recognition,stale) ?: run {
            progress("$step · 等待识别原声")
            transcriptWorker.submit<VideoTranscript> {
                var result: VideoTranscript? = null
                extractor.extract(clip,null,cookie,options,stale,{ progress("$step · $it") }) {
                    if (it.complete) result = it
                }
                checkNotNull(result) { "原声识别未完成" }
            }.get()
        }
        if (stale()) return
        merged.append(content)
        val now = SystemClock.elapsedRealtime()
        if (index == video.parts.lastIndex || content.rows.isNotEmpty() && (last == 0L || now-last >= 1000L)) {
            publish(merged.snapshot())
            last = now
        }
    }
}

// Only compress when a full summary cannot fit. Notes never become playable citations.
internal fun combinedSummary(title: String, text: VideoTranscript, question: String,
                             history: List<QuestionTurn>, context: QuestionContext, expanded: Boolean,
                             compress: (String,Int)->String): QuestionPrompt {
    val room = context.inputBudget-1200-textCost(question)
    val cost = text.rows.sumOf { textCost(it.text)+26 }
    if (cost <= room) {
        return QuestionPrompt.make(title,text,question,history,context,expanded,preferFull=true)
    }
    val body = text.rows.joinToString("\n") { "${text.quote(it).label}  ${it.text}" }
    val notes = compress(body,room/3)
    val digest = text.copy(rows=listOf(Cue(0,text.duration,notes)),source="全片分段笔记",parts=emptyList())
    return QuestionPrompt.make(title,digest,question,history,context,expanded,notes=true)
}

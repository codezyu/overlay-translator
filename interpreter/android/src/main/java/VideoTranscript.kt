package app.interpreter.bili

import android.content.Context
import android.os.SystemClock
import java.util.TreeMap

// Keep one recognizer in memory across the question and audiobook workspaces.
internal val transcriptWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
    Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        task.run()
    },"video-asr")
}

/** A question always sees a single immutable version, even if ASR advances. */
internal data class VideoTranscript(
    val rows: List<Cue>, val source: String, val covered: Long, val duration: Long,
    val complete: Boolean, val ranges: List<LongRange>, val parts: List<PartSpan> = emptyList()
) {
    fun scope() = if (complete) "已提取全部内容" else
        "已提取 ${mediaTime(covered)} / ${mediaTime(duration)}"
}

internal fun subtitleTranscript(track: Track, durationMs: Long): VideoTranscript {
    val rows = track.lines.mapIndexedNotNull { i,text ->
        val start = track.bounds[i*2].coerceAtLeast(0)
        val end = track.bounds[i*2+1]
        if (text.isBlank() || end <= start) null else Cue(start,end,text)
    }.sortedBy { it.start }
    check(rows.isNotEmpty()) { "没有可用的字幕内容" }
    val duration = maxOf(durationMs,rows.last().end)
    return VideoTranscript(rows,track.language.ifBlank { "视频" }+"字幕",duration,duration,true,listOf(0L until duration))
}

internal class TranscriptBuffer(private val duration: Long, private val source: String) {
    val count = ((duration+FAST_SLOT-1)/FAST_SLOT).toInt()
    private val windows = TreeMap<Int,List<Cue>>()
    val size get() = windows.size
    fun put(index: Int, lines: List<Cue>) {
        require(index in 0 until count)
        windows[index] = lines
    }
    fun snapshot(): VideoTranscript {
        val ranges = ArrayList<LongRange>()
        for (i in windows.keys) {
            val start = i*FAST_SLOT
            val end = minOf(start+FAST_SLOT,duration)
            val last = ranges.lastOrNull()
            if (last != null && last.last+1 == start) ranges[ranges.lastIndex] = last.first until end
            else ranges.add(start until end)
        }
        return VideoTranscript(windows.values.flatten(),source,ranges.sumOf { it.last-it.first+1 },
            duration,size==count,ranges)
    }
}

// Publish cache hits even when a resume position left holes earlier in the clip.
// A silent interval still counts toward coverage. Never submit speech twice.
internal fun extractWindows(buffer: TranscriptBuffer, cached: (Int) -> List<Cue>?,
                            recognize: (Int) -> List<Cue>, cancelled: () -> Boolean,
                            publish: (VideoTranscript) -> Unit, clock: () -> Long) {
    val missing = ArrayList<Int>()
    var sent = 0
    var last = 0L
    fun deliver(force: Boolean) {
        if (cancelled()) throw TaskCancelled()
        if (sent == buffer.size || !force && sent > 0 && clock()-last < 300L) return
        sent = buffer.size
        last = clock()
        publish(buffer.snapshot())
    }
    for (i in 0 until buffer.count) {
        if (cancelled()) throw TaskCancelled()
        val hit = cached(i)
        if (hit == null) missing.add(i) else {
            buffer.put(i,hit)
            deliver(false)
        }
    }
    deliver(true)
    for (i in missing) {
        if (cancelled()) throw TaskCancelled()
        buffer.put(i,recognize(i))
        deliver(false)
    }
    deliver(true)
}

internal class VideoTextExtractor(context: Context, private val resources: ResourceScheduler) {
    private val app = context.applicationContext
    @Volatile private var audio: AnalysisAudio? = null
    fun trim() = audio?.trim()

    fun extract(clip: Clip, subtitles: SubtitleInput?, cookie: String?, options: QuestionOptions,
                cancelled: () -> Boolean, status: (String) -> Unit, publish: (VideoTranscript) -> Unit) {
        if (cancelled()) throw TaskCancelled()
        if (subtitles != null) {
            publish(subtitleTranscript(subtitles.track,clip.durationMs))
            return
        }
        val mode = options.recognition
        check(mode != Recognition.OFF) { "视频没有字幕，请在问答设置中选择语音识别" }
        check(clip.durationMs > 0) { "无法确定视频时长" }
        val input = AnalysisAudio(app,clip,cookie,true,cancelled)
        val base = scriptFolder(app.filesDir,clip,clip.durationMs,asrIdentity(mode))
        val buffer = TranscriptBuffer(clip.durationMs,"原声识别")
        audio = input
        try {
            val client = ModelClient(cancelled=cancelled)
            val recognizer = AsrProvider { samples ->
                val service = checkNotNull(options.speech) { "请选择语音识别服务" }
                client.recognize(service.workspace,service.key,samples)
            }
            TranscriptSource(app,base,input,mode,recognizer,clip.durationMs,FAST_SLOT).use { speech ->
                extractWindows(buffer,speech::cached,{ index ->
                    if (resources.yieldQuestionAudio()) {
                        status("同传正在缓冲，稍后继续识别")
                        repeat(10) {
                            if (cancelled()) throw TaskCancelled()
                            if (resources.yieldQuestionAudio()) Thread.sleep(120)
                        }
                    }
                    speech.recognize(index,status,cancelled)
                },cancelled,publish,SystemClock::elapsedRealtime)
            }
        } finally {
            audio = null
            input.trim()
        }
    }
}

// Complete cache hits must never wait behind a different video's ASR.
internal fun completeTranscript(duration: Long, cancelled: () -> Boolean,
                                cached: (Int) -> List<Cue>?): VideoTranscript? {
    if (duration <= 0) return null
    val buffer = TranscriptBuffer(duration,"原声识别")
    for (index in 0 until buffer.count) {
        if (cancelled()) throw TaskCancelled()
        buffer.put(index,cached(index) ?: return null)
    }
    return buffer.snapshot()
}

internal fun cachedSpeech(files: java.io.File, clip: Clip, mode: Recognition,
                          cancelled: () -> Boolean): VideoTranscript? {
    if (mode == Recognition.OFF) return null
    val dir = java.io.File(scriptFolder(files,clip,clip.durationMs,asrIdentity(mode)),"source")
    if (!dir.isDirectory) return null
    val raw = ScriptStore(dir)
    return completeTranscript(clip.durationMs,cancelled) { i ->
        sourceWindow(i,FAST_SLOT,clip.durationMs) { raw.read(it) }
    }
}

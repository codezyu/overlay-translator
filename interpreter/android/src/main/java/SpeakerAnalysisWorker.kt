package app.interpreter.bili

import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock

internal data class SpeakerControl(
        val sessionId: Int,
        val enabled: Boolean,
        val autoVoice: Boolean,
        val audio: AnalysisAudio?,
        val hasTrack: Boolean,
        val hasPacks: Boolean,
        val jumpGen: Int,
        val positionMs: Long,
        val durationMs: Long,
        val ended: Boolean,
        val retryToken: Int,
        val tight: Boolean = false,
        val buffering: Boolean = false,
    )

// Owns the native speaker models. Only committed windows count as complete.
internal class SpeakerAnalysisWorker(
    private val store:SpeakerModelStore,
    private val progress:(Int,String,Int?)->Unit,
    private val commit:(Int,Int,AnalysisWindow,WindowResult,(Boolean)->Unit)->Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    val timing = TaskMeter { SystemClock.elapsedRealtime() }
    private val lock = java.lang.Object()
    private class Ack {
        var done = false
        var committed = false
    }

    @Volatile private var control = SpeakerControl(0, false, false, null, false, false, 0, 0L, 0L, false, 0)
    @Volatile private var cancelGeneration = 0
    @Volatile private var closed = false
    // 仅分析线程访问
    private var workerSession = -1
    private val workerDone = HashSet<Int>()
    private var workerDiarizer: SpeakerDiarizer? = null
    private var workerModelKey = ""
    private var workerFailed: String? = null
    private var workerFailedRetry = -1
    private var workerFailedSession = -1

    private val worker = Thread(Runnable { workerLoop() }, "multi-speaker-analysis").apply { isDaemon = true }

    fun start() = worker.start()
    fun cancel() { cancelGeneration++; timing.clear() }
    fun close() {
        closed = true
        cancel()
        synchronized(lock) { lock.notifyAll() }
    }

    fun update(next:SpeakerControl) {
        synchronized(lock) {
            control = next
            lock.notifyAll()
        }
    }

    private var lastReport = 0L
    private var lastPhase = ""
    private fun report(session:Int,text:String,value:Int?) {
        val now = SystemClock.elapsedRealtime()
        if (value != null && value in 1..99 && text == lastPhase && now-lastReport < 250) return
        lastPhase = text
        lastReport = now
        val token = cancelGeneration
        main.post { if (!closed && token == cancelGeneration) progress(session,text,value) }
    }

    // Check identity while holding the monitor so an update between planning
    // and sleeping is never lost. No polling when playback is idle.
    private fun awaitChange(previous: SpeakerControl) {
        synchronized(lock) {
            while (!closed && control === previous) lock.wait()
        }
    }

    private fun waitBriefly(ms: Long) {
        synchronized(lock) {
            if (!closed) runCatching { lock.wait(ms) }
        }
    }

    private fun friendlyError(error: Throwable?): String {
        val raw = error?.message?.takeIf { it.isNotBlank() } ?: error?.javaClass?.simpleName ?: "未知错误"
        return raw.replace(
            "Invalid OfflineSpeakerDiarizationConfig: failed to create native OfflineSpeakerDiarization",
            "识别模型加载失败",
        ).replace(
            "Invalid SpeakerEmbeddingExtractorConfig: failed to create native SpeakerEmbeddingExtractor",
            "声纹模型加载失败",
        ).take(100)
    }

    private fun workerLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        val planner = WindowPlanner()
        try {
            while (true) {
                val cancelAt = cancelGeneration
                val c = control
                if (closed) break
                if (c.sessionId != workerSession) {
                    workerSession = c.sessionId
                    workerDone.clear()
                    workerFailed = null
                    workerFailedRetry = -1
                    workerFailedSession = -1
                    closeDiarizer()
                }
                val audio = c.audio
                if (!c.enabled || !c.autoVoice || !c.hasTrack || audio == null ||
                    !c.hasPacks
                ) {
                    closeDiarizer()
                    awaitChange(c)
                    continue
                }
                val next = planner.nextWindow(c.positionMs, c.durationMs, c.ended, workerDone)
                // Never change window boundaries or model parameters. During a
                // stall only skip starting speculative windows ahead of the playhead.
                if (next == null || !c.ended && (c.buffering || c.tight && next.retainedStartMs > c.positionMs)) {
                    awaitChange(c)
                    continue
                }
                val paths = store.paths()
                if (paths == null) {
                    report(c.sessionId, "音色与角色需要下载识别模型", null)
                    awaitChange(c)
                    continue
                }
                if (workerFailed != null && workerFailedSession == c.sessionId && workerFailedRetry == c.retryToken) {
                    report(c.sessionId, "声纹不可用：$workerFailed", null)
                    awaitChange(c)
                    continue
                }
                val modelKey = paths.segmentation.absolutePath + "|" + paths.embedding.absolutePath
                if (workerDiarizer == null || workerModelKey != modelKey) {
                    closeDiarizer()
                    report(c.sessionId, "正在加载识别模型…", null)
                    val created = runCatching { SpeakerDiarizer(paths) }
                    val diarizer = created.getOrNull()
                    if (diarizer == null) {
                        val message = friendlyError(created.exceptionOrNull())
                        workerFailed = message
                        workerFailedSession = c.sessionId
                        workerFailedRetry = c.retryToken
                        report(c.sessionId, "声纹不可用：$message", null)
                        awaitChange(c)
                        continue
                    }
                    workerDiarizer = diarizer
                    workerModelKey = modelKey
                    workerFailed = null
                }
                val cancelled = { closed || cancelGeneration != cancelAt }
                val session = c.sessionId
                val jump = c.jumpGen
                report(session, "正在识别说话人…", 0)
                val attempt = timing.start(next.index+1,mediaMs=next.endMs-next.startMs)
                val result = runCatching {
                    val pcm = audio.read(next.startMs,next.endMs,
                        { text, pct -> report(session,text,pct) },cancelled)
                    if (cancelled()) throw TaskCancelled()
                    val speakers = workerDiarizer!!.analyze(
                        pcm.samples,
                        pcm.baseMs,
                        next.retainedStartMs,
                        next.retainedEndMs,
                        cancelled,
                    ) { p -> report(session, "正在识别说话人", p) }
                    SpeakerSampleSelector.collect(pcm,speakers,PersonalVoices.available && PersonalVoices.automatic,
                        PersonalVoices.deep,cancelled)
                }
                val failure = result.exceptionOrNull()
                timing.finish(attempt,failure != null,failure is TaskCancelled || cancelled())
                if (failure != null) {
                    if (failure is TaskCancelled || cancelled()) {
                        waitBriefly(30)
                        continue
                    }
                    val message = when (failure) {
                        is AudioException -> failure.message ?: "音轨不可用"
                        else -> friendlyError(failure)
                    }
                    workerFailed = message
                    workerFailedSession = session
                    workerFailedRetry = c.retryToken
                    report(session, "声纹不可用：$message", null)
                    awaitChange(c)
                    continue
                }
                val ack = Ack()
                fun complete(accepted: Boolean) {
                    synchronized(lock) {
                        ack.committed = accepted
                        ack.done = true
                        lock.notifyAll()
                    }
                }
                main.post {
                    if (cancelled()) complete(false)
                    else commit(session,jump,next,result.getOrThrow(),::complete)
                }
                synchronized(lock) {
                    while (!ack.done && !closed) {
                        lock.wait()
                    }
                }
                if (ack.committed) workerDone.add(next.index)
            }
        } finally {
            closeDiarizer()
        }
    }

    private fun closeDiarizer() {
        workerDiarizer?.let { runCatching { it.close() } }
        workerDiarizer = null
        workerModelKey = ""
    }
}

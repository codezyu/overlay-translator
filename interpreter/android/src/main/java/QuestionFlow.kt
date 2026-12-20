package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import java.util.concurrent.Executors

// Stopping extraction must not cancel a question about an earlier snapshot.
// Replacing a video invalidates both, including callbacks already in the UI queue.
internal class QuestionEpoch {
    @Volatile private var input = 0L
    @Volatile private var answer = 0L
    fun nextInput(): () -> Boolean {
        val stamp = ++input
        return { stamp != input }
    }
    fun nextAnswer(): () -> Boolean {
        val stamp = ++answer
        return { stamp != answer }
    }
    fun reset() { input++; answer++ }
}

internal data class QuestionState(
    val link: String = "", val clip: Clip? = null, val text: VideoTranscript? = null,
    val extracting: Boolean = false, val status: String = "", val inputInterrupted: Boolean = false,
    val conversation: Conversation = Conversation(), val asking: String = "",
    val waiting: Boolean = false, val error: String = "", val started: Long = 0L,
    val changingChat: Boolean = false, val records: List<QuestionRecord> = emptyList()
) {
    val busy get() = asking.isNotEmpty() && error.isEmpty()
    val ready get() = text?.rows?.isNotEmpty() == true
    val canAsk get() = clip != null && !changingChat && !busy && (ready || extracting)
    val sourceLine get() = when {
        inputInterrupted -> if (ready && !status.startsWith("已暂停")) "$status · 已有 ${text?.rows?.size} 条" else status
        extracting && text?.complete == true -> status
        text?.complete == true && ready -> "${text.source} · ${text.rows.size} 条 · ${mediaTime(text.duration)}"
        text?.complete == true -> "未识别到人声"
        extracting && text != null -> "${text.scope()} · ${text.rows.size} 条"
        else -> status
    }
}

internal class QuestionFlow(context: Context, resources: ResourceScheduler, private val render: (QuestionState) -> Unit) {
    private val app = context.applicationContext
    val settings = QuestionPreferences(app)
    private val history = QuestionHistory(app)
    private val store = ResolvedVideo(app)
    private val extractor = VideoTextExtractor(app,resources)
    private val main = Handler(Looper.getMainLooper())
    private val epochs = QuestionEpoch()
    private val input = Executors.newSingleThreadExecutor { r -> Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        r.run()
    },"video-transcript") }
    private val model = Executors.newSingleThreadExecutor { r -> Thread(r,"video-question") }
    private val storage = Executors.newSingleThreadExecutor { r -> Thread(r,"conversation-store") }
    @Volatile private var closed = false
    private var recordVersion = 0L
    var state = QuestionState()
        private set

    private fun update(next: QuestionState) {
        state = next
        render(next)
    }

    fun open(link: String, known: Clip? = null) {
        if (link.isBlank()) return
        epochs.reset()
        recordVersion++
        update(QuestionState(link=link.trim(),extracting=true,status="正在打开视频…"))
        start(known)
    }

    fun retryInput(refreshSubtitles: Boolean = false) {
        if (state.link.isBlank() || state.extracting) return
        update(state.copy(extracting=true,inputInterrupted=false,
            status=if (refreshSubtitles) "正在刷新字幕…" else "正在读取已有内容…"))
        start(state.clip,refreshSubtitles)
    }

    private fun start(known: Clip?, refreshSubtitles: Boolean = false) {
        val link = state.link
        val options = settings.options()
        val cookie = CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        val stale = epochs.nextInput()
        val retry = state.clip != null
        fun post(action: () -> Unit) {
            if (!stale()) main.post { if (!stale()) action() }
        }
        input.execute {
            try {
                if (stale()) return@execute
                val clip = known ?: store.resolve(link,false) { !stale() }
                if (stale()) return@execute
                val saved = if (!retry) storage.submit<Pair<Conversation,List<QuestionRecord>>> {
                    if (stale()) throw TaskCancelled()
                    history.select(clip,link) to history.list(clip.questionKey)
                }.get() else null
                post {
                    update(state.copy(clip=clip,conversation=saved?.first ?: state.conversation,
                        records=saved?.second ?: state.records,status="正在读取字幕…"))
                }
                val subtitles = store.subtitles(clip,cookie,refreshSubtitles) { !stale() }
                var previous = ""
                var stamp = 0L
                extractor.extract(clip,subtitles,cookie,options,stale,{ message ->
                    val now = SystemClock.elapsedRealtime()
                    if (previous != message && (previous.isEmpty() || now-stamp >= 250L)) {
                        stamp = now
                        previous = message
                        post { update(state.copy(status=message)) }
                    }
                }) { content ->
                    post {
                        update(state.copy(text=content,extracting=!content.complete,status=content.scope()))
                        if (state.waiting) {
                            if (state.ready) send()
                            else if (content.complete) fail("还没有可用于回答的人声文字")
                        }
                    }
                }
            } catch (e: Exception) {
                post {
                    update(state.copy(extracting=false,status=analysisFailure(e),inputInterrupted=true))
                    if (state.waiting) fail("内容提取中断，请重试")
                }
            }
        }
    }

    fun stopInput() {
        epochs.nextInput()
        update(state.copy(extracting=false,inputInterrupted=true,
            status=state.text?.let { "已暂停 · ${it.scope()}" } ?: "提取已暂停"))
        if (state.waiting) fail("提取已暂停，可继续提取后重试")
    }

    fun ask(question: String) {
        val q = question.trim()
        if (q.isEmpty() || !state.canAsk) return
        update(state.copy(asking=q,waiting=!state.ready,error="",started=SystemClock.elapsedRealtime()))
        if (state.ready) send()
    }

    private fun send() {
        val clip = state.clip ?: return
        val text = state.text ?: return
        val q = state.asking
        val chat = state.conversation
        val options = settings.options()
        if (options.service == TextService.OFF) {
            fail("请在问答设置中选择文本服务")
            return
        }
        val stale = epochs.nextAnswer()
        update(state.copy(waiting=false,started=SystemClock.elapsedRealtime()))
        model.execute {
            if (stale()) return@execute
            try {
                val prompt = QuestionPrompt.make(clip.title,text,q,chat.turns,options.context)
                if (stale()) return@execute
                val reply = options.answer(prompt,chat.id,stale)
                if (stale()) return@execute
                val turn = QuestionTurn(q,reply)
                val updated = chat.append(turn)
                val records = storage.submit<List<QuestionRecord>> {
                    if (stale()) throw TaskCancelled()
                    history.append(clip,chat.id,turn)
                    history.list(clip.questionKey)
                }.get()
                main.post {
                    if (stale()) return@post
                    update(state.copy(conversation=updated,records=records,asking="",error="",waiting=false))
                }
            } catch (e: Exception) {
                if (!stale()) main.post {
                    if (!stale()) fail(if (e is ModelInputTooLong) "内容超出模型限制，请换用长上下文模型" else analysisFailure(e))
                }
            }
        }
    }

    private fun fail(reason: String) = update(state.copy(error=reason,waiting=false))
    fun stopAnswer() {
        epochs.nextAnswer()
        update(state.copy(asking="",waiting=false,error=""))
    }
    fun changeChat(action: ChatAction, id: String? = null, name: String = "") {
        val clip = state.clip ?: return
        if (state.changingChat) return
        if (action == ChatAction.DELETE && id != null && id != state.conversation.id) {
            storage.execute {
                val records = runCatching {
                    history.removeChat(clip,id)
                    history.compactIfNeeded()
                    history.list(clip.questionKey)
                }.getOrNull()
                main.post {
                    if (!closed && records != null && state.clip?.questionKey == clip.questionKey)
                        update(state.copy(records=records))
                }
            }
            return
        }
        val link = state.link
        val stale = epochs.nextAnswer()
        update(state.copy(asking="",waiting=false,error="",changingChat=true))
        storage.execute {
            val result = runCatching {
                val chat = history.select(clip,link,action,id,name)
                if (action == ChatAction.CLEAR || action == ChatAction.DELETE) runCatching { history.compactIfNeeded() }
                chat to history.list(clip.questionKey)
            }
            main.post {
                if (stale()) return@post
                result.onSuccess { (chat,records) ->
                    update(state.copy(conversation=chat,records=records,changingChat=false))
                }.onFailure { update(state.copy(changingChat=false,error="切换对话失败，请重试")) }
            }
        }
    }
    fun recent(all: Boolean = false, callback: (List<QuestionRecord>) -> Unit) {
        val stamp = ++recordVersion
        storage.execute {
            val records = runCatching { history.list(recentOnly=!all) }.getOrDefault(emptyList())
            main.post { if (!closed && stamp == recordVersion) callback(records) }
        }
    }
    fun forget(clip: Clip, callback: (List<QuestionRecord>) -> Unit) {
        storage.execute { runCatching { history.forget(clip);history.compactIfNeeded() } }
        recent(callback=callback)
    }
    fun leave() {
        epochs.reset()
        update(QuestionState())
    }
    fun trim() = extractor.trim()
    fun close() {
        closed = true
        epochs.reset()
        main.removeCallbacksAndMessages(null)
        input.shutdownNow()
        model.shutdownNow()
        storage.execute { history.close() }
        storage.shutdown()
    }
}

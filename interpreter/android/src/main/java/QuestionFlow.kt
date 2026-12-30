package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import java.util.concurrent.Executors

// Stopping extraction must not cancel a question about an earlier snapshot.
// Removing a video invalidates both, including callbacks already in the UI queue.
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
    val waiting: Boolean = false, val waitForComplete: Boolean = false, val error: String = "", val started: Long = 0L,
    val commentJob: Boolean = false, val commentProgress: String = "",
    val commentPreview: CommentReport? = null, val deferredInput: Boolean = false,
    val deep: Boolean = false, val changingChat: Boolean = false, val records: List<QuestionRecord> = emptyList()
) {
    val busy get() = asking.isNotEmpty() && error.isEmpty()
    val ready get() = text?.rows?.isNotEmpty() == true
    val canSummarizeComments get() = clip != null && !changingChat && !busy
    val canAsk get() = canSummarizeComments && (ready || extracting || deferredInput)
    val sourceLine get() = when {
        inputInterrupted -> if (ready && !status.startsWith("已暂停")) "$status · 已有 ${text?.rows?.size} 条" else status
        extracting && (clip?.allParts == true || text?.complete == true) -> status
        text?.complete == true && ready -> "${text.source} · ${text.rows.size} 条 · ${mediaTime(text.duration)}"
        text?.complete == true -> "未识别到人声"
        extracting && text != null -> "${text.scope()} · ${text.rows.size} 条"
        else -> status
    }
}

class InterpreterApplication : android.app.Application() {
    internal val questions by lazy { QuestionFlow(this) }
    private val bookState = lazy { BookFlow(this) }
    internal val books by bookState
    internal fun pauseBook() { if (bookState.isInitialized()) books.reader.pause() }
}

// Application lifetime. A page observes only the selected video. All selection,
// cancellation and publication happen on the main thread.
internal class QuestionFlow(private val app: Context) {
    internal lateinit var budget: ResourceScheduler
    val settings = QuestionPreferences(app)
    private val history = QuestionHistory(app)
    private val store = ResolvedVideo(app)
    private val notifications = QuestionNotifications(app)
    private val main = Handler(Looper.getMainLooper())
    private fun pool(n: Int, name: String) = Executors.newFixedThreadPool(n) { r -> Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        r.run()
    },name) }
    private val multiInput = pool(1,"video-parts")
    private val input = pool(2,"video-transcript")
    private val audio = transcriptWorker
    private val model = pool(2,"video-question")
    private val storage = pool(1,"conversation-store")
    private val videos = mutableListOf<Video>()
    private var selected: Video? = null
    private val home = QuestionState()
    val state get() = selected?.s ?: home
    private var observer: (() -> Unit)? = null
    private var recordVersion = 0L
    private var navigation = 0L
    var revision = 0L
        private set
    @Volatile private var protectedVideos = emptySet<String>()
    @Volatile private var pruneVersion = 0L
    @Volatile private var cleanupDeferred = false
    // A restored conversation must be protected before the first cleanup.
    fun homeShown() { if (selected == null) prune() }
    fun observe(listener: () -> Unit) { observer = listener }
    fun detach(listener: () -> Unit) {
        if (observer === listener) {
            observer = null
            recordVersion++
            navigation++
        }
    }

    private inner class Video(link: String, val key: String) {
        var s = QuestionState(link=link,extracting=true,status="正在打开视频…")
        var resolved: Clip? = null
        val jobs = QuestionJobs()
        val epochs = QuestionEpoch()
        val extractor = VideoTextExtractor(app,budget)
        var target: String? = null
        var inputToken = Any()
        var requestComments = false
        val active get() = s.extracting || jobs.active > 0 || s.changingChat
        fun update(next: QuestionState = s) {
            s = jobs.project(next)
            changed(this)
        }
        fun cancel() {
            epochs.reset()
            jobs.cancelAll()
            extractor.trim()
        }
    }

    private fun changed(video: Video? = null) {
        notifications.sync(videos.count { it.s.extracting },videos.sumOf { it.jobs.active })
        // Drop old transcript snapshots. The source windows and chats are on disk.
        val keep = if (settings.recentLimit == 0) 3 else 0
        videos.filter { it !== selected && !it.active }.dropLast(keep).forEach { it.cancel(); videos.remove(it) }
        val next = videos.filter { it === selected || it.active }.mapNotNull { it.resolved?.questionKey }.toSet()
        // Until the link has a CID, even an older record may own this job.
        val pending = selected != null || videos.any { it.active && it.s.clip == null }
        if (next != protectedVideos || pending != cleanupDeferred) {
            cleanupDeferred = pending
            protectedVideos = next
            prune()
        }
        if (selected == null || video == null || selected === video) observer?.invoke()
    }

    fun seen(session: String) {
        val v = selected ?: return
        val s = v.s
        if (v.target != null && v.target != session) return
        if (s.changingChat || s.conversation.id != session || s.records.none { it.id == session && it.unread }) return
        v.s = s.copy(records=s.records.map { if (it.id == session) it.copy(unread=false) else it })
        revision++
        storage.execute {
            runCatching { history.seen(session,s.conversation.turns.size); notifications.clear(session) }
        }
    }

    fun setLimit(limit: Int) {
        settings.recentLimit = limit
        changed()
        prune()
    }

    private fun prune() {
        val version = ++pruneVersion
        val limit = settings.recentLimit
        if (limit == 0 || cleanupDeferred) return
        storage.execute {
            if (version != pruneVersion) return@execute
            runCatching {
                val ids = history.prune(limit,{ protectedVideos },{ cleanupDeferred || version != pruneVersion })
                ids.forEach { notifications.clear(it); settings.expand(it,false) }
                if (ids.isNotEmpty()) {
                    main.post { revision++; if (selected == null) observer?.invoke() }
                    history.compactIfNeeded()
                }
            }.onFailure {
                main.post { android.widget.Toast.makeText(app,"清理问答记录失败，将在下次打开时重试",android.widget.Toast.LENGTH_SHORT).show() }
            }
        }
    }

    fun tasks(): List<QuestionTaskRow> = videos.flatMap { v ->
        val s = v.s
        val title = s.clip?.title ?: s.link
        buildList {
            if (s.extracting || s.inputInterrupted) add(QuestionTaskRow(s.link,s.clip,null,title,s.sourceLine,v.inputToken))
            for (job in v.jobs.all) {
                val phase = when {
                    job.error.isNotEmpty() -> "待重试"
                    job.comments -> job.progress
                    job.waiting && job.waitForComplete -> "等提取完自动总结"
                    job.waiting -> "等待原文"
                    else -> "回答中"
                }
                add(QuestionTaskRow(s.link,s.clip,job.chat.id,title,"$phase · ${job.question}",job.token))
            }
        }
    }

    fun cancelTask(task: QuestionTaskRow) {
        val id = task.session
        if (id != null) {
            val v = videos.find { it.jobs[id]?.token === task.token } ?: return
            v.jobs.cancel(id)
            v.update()
        } else {
            val v = videos.find { it.inputToken === task.token } ?: return
            v.epochs.nextInput()
            v.jobs.cancelWaiting()
            v.update(v.s.copy(extracting=false,inputInterrupted=false,status="已取消提取"))
            if (!v.active && v !== selected && v.s.text == null) {
                videos.remove(v)
                v.cancel()
                changed()
            }
        }
    }

    private fun select(v: Video, target: String?) {
        selected = v
        videos.remove(v)
        videos.add(v)
        v.target = target
        changed()
        if (v.s.clip != null && target != null && target != v.s.conversation.id) changeChat(ChatAction.SWITCH,target)
    }

    fun open(link: String, known: Clip? = null, session: String? = null, restoring: Boolean = false, comments: Boolean = false) {
        if (link.isBlank()) return
        navigation++
        val key = if (known?.allParts == true) known.questionKey else resolutionKey(link)
        val existing = videos.find {
            if (known != null && it.resolved != null) it.resolved?.questionKey == known.questionKey else it.key == key
        }
        if (existing != null) {
            select(existing,session)
            if (comments) requestComments(existing)
            return
        }
        val v = Video(link.trim(),key)
        v.requestComments = comments
        select(v,session)
        start(v,known,false,!restoring)
    }

    fun retryInput(refreshSubtitles: Boolean = false) {
        val v = selected ?: return
        if (v.s.extracting) return
        v.update(v.s.copy(extracting=true,inputInterrupted=false,deferredInput=false,
            status=if (refreshSubtitles) "正在刷新字幕…" else "正在读取已有内容…"))
        start(v,v.s.clip,refreshSubtitles,true)
    }

    private fun start(v: Video, known: Clip?, refresh: Boolean, notify: Boolean) {
        v.inputToken = Any()
        v.update()
        val link = v.s.link
        val options = settings.options()
        val cookie = CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        val stale = v.epochs.nextInput()
        fun post(action: () -> Unit) {
            if (!stale()) main.post { if (!stale()) action() }
        }
        fun failed(e: Exception) = post {
            v.update(v.s.copy(extracting=false,status=analysisFailure(e),inputInterrupted=true))
            v.jobs.all.filter { it.waiting }.forEach { fail(v,it,"内容提取中断，请重试") }
        }
        fun deliver(clip: Clip, content: VideoTranscript, announce: Boolean) = post {
            if (announce && content.complete) {
                // Enqueue the recency update before releasing protection and pruning.
                val id = v.s.conversation.id
                storage.execute {
                    runCatching { history.markExtracted(clip,id) }
                    main.post { revision++; if (selected == null) observer?.invoke() }
                }
            }
            val records = if (announce && content.complete) v.s.records.map {
                if (it.id == v.s.conversation.id) it.copy(unread=true) else it
            } else v.s.records
            v.update(v.s.copy(text=content,extracting=!content.complete,status=content.scope(),records=records))
            if (settings.completionAlerts && announce && notify && content.complete) notifications.result(v.s.conversation.id,
                if (v.s.ready) "视频提取完成" else "未识别到人声",clip.title)
            v.jobs.all.filter { it.waiting }.forEach { job ->
                if (job.accepts(content)) send(v,job)
                else if (content.complete) fail(v,job,"还没有可用于回答的人声文字")
            }
        }
        fun extract(clip: Clip) {
            if (stale()) return
            try {
                var previous = ""
                var stamp = 0L
                v.extractor.extract(clip,null,cookie,options,stale,{ message ->
                    val now = SystemClock.elapsedRealtime()
                    if (previous != message && (previous.isEmpty() || now-stamp >= 250L)) {
                        stamp = now
                        previous = message
                        post { v.update(v.s.copy(status=message)) }
                    }
                }) { content -> deliver(clip,content,true) }
            } catch (e: Exception) { failed(e) }
        }
        fun read(clip: Clip) = (if (clip.allParts) multiInput else input).execute {
            if (stale()) return@execute
            try {
                if (clip.allParts) {
                    readParts(PartCatalog.fetch(clip.id).scopeFor(clip),store,app.filesDir,v.extractor,cookie,options,refresh,stale,
                        { message -> post { v.update(v.s.copy(status=message)) } },
                        { content -> deliver(clip,content,true) })
                    return@execute
                }
                var cached = false
                val subs = store.subtitles(clip,cookie,refresh,{ cached = true }) { !stale() }
                if (subs == null) {
                    val saved = cachedSpeech(app.filesDir,clip,options.recognition,stale)
                    if (saved != null) {
                        deliver(clip,saved,false)
                        return@execute
                    }
                    post { v.update(v.s.copy(status="等待识别原声…")) }
                    audio.execute { extract(clip) }
                } else deliver(clip,subtitleTranscript(subs.track,clip.durationMs),!cached)
            } catch (e: Exception) { failed(e) }
        }
        fun resolved(clip: Clip) {
            val other = videos.find { it !== v && it.resolved?.questionKey == clip.questionKey }
            if (other != null) {
                videos.remove(v)
                v.cancel()
                if (selected === v) select(other,v.target) else changed()
                if (v.requestComments) requestComments(other)
                return
            }
            v.resolved = clip
            changed(v)
            if (v.s.clip != null) { read(clip); return }
            storage.execute {
                if (stale()) return@execute
                try {
                    val chat = history.select(clip,link)
                    val records = history.list(clip.questionKey)
                    post {
                        revision++
                        val comments = v.requestComments
                        v.requestComments = false
                        val deferred = comments || (v.target!=null && chat.turns.isNotEmpty() &&
                            chat.turns.all { it.answer.comments!=null })
                        val state = v.s.copy(clip=clip,conversation=chat,records=records,deferredInput=deferred,
                            extracting=!deferred,status=if (deferred) "未提取视频原文" else "正在读取字幕…")
                        if (comments) {
                            // Attach the job before releasing input protection, even if the page was left.
                            v.s = state
                            requestComments(v)
                        } else v.update(state)
                        prune()
                        if (selected === v && v.target != null && v.target != chat.id)
                            changeChat(ChatAction.SWITCH,v.target)
                        if (!deferred) read(clip)
                    }
                } catch (e: Exception) { failed(e) }
            }
        }
        if (known != null) resolved(known)
        else input.execute {
            if (stale()) return@execute
            try {
                val clip = store.resolve(link,false) { !stale() }
                post { resolved(clip) }
            } catch (e: Exception) { failed(e) }
        }
    }

    fun stopInput() { selected?.let(::stop) }
    private fun stop(v: Video) {
        v.requestComments = false
        v.epochs.nextInput()
        v.update(v.s.copy(extracting=false,inputInterrupted=true,
            status=v.s.text?.let { "已暂停 · ${it.scope()}" } ?: "提取已暂停"))
        v.jobs.all.filter { it.waiting }.forEach { fail(v,it,"提取已暂停，可继续提取后重试") }
    }

    fun askComments() { selected?.let(::requestComments) }

    private fun requestComments(v: Video) {
        if (v.s.clip == null) {
            v.requestComments = true
            if (!v.s.extracting) {
                v.update(v.s.copy(extracting=true,inputInterrupted=false,status="正在打开视频…"))
                start(v,null,false,false)
            }
            return
        }
        if (!v.s.canSummarizeComments) return
        val job = QuestionJob(v.s.conversation,"评论总结",settings.options(),
            SystemClock.elapsedRealtime(),waiting=false,comments=true)
        v.jobs.start(job)
        send(v,job)
    }

    fun ask(question: String, expanded: Boolean, waitForComplete: Boolean = false) {
        val v = selected ?: return
        val q = question.trim()
        if (q.isEmpty() || !v.s.canAsk) return
        if (v.s.deferredInput || waitForComplete && !v.s.extracting && v.s.text?.complete != true) retryInput()
        val waiting = !v.s.ready || waitForComplete && (v.s.extracting || v.s.text?.complete != true)
        val job = QuestionJob(v.s.conversation,q,settings.options(),SystemClock.elapsedRealtime(),waiting,expanded,waitForComplete)
        v.jobs.start(job)
        if (job.waiting) v.update() else send(v,job)
    }

    private fun send(v: Video, job: QuestionJob) {
        val clip = v.s.clip ?: return
        val text = v.s.text
        val chat = job.chat
        val cookie = if (job.comments) CookieManager.getInstance().getCookie(Bili.api+"/x/v2/reply/main") else null
        job.waiting = false
        job.started = SystemClock.elapsedRealtime()
        v.update()
        model.execute {
            if (job.cancelled) return@execute
            try {
                val reply = if (job.comments) {
                    commentAnswer(clip,job.options,{ job.cancelled },
                        { bv,path -> Bili.commentData(bv,path,cookie) },preview={ report ->
                            main.post {
                                if (v.jobs.current(job)) {
                                    job.preview = report
                                    v.update()
                                }
                            }
                        },progress={ progress ->
                            main.post {
                                if (v.jobs.current(job) && job.error.isEmpty()) {
                                    job.progress = progress
                                    v.update()
                                }
                            }
                        })
                } else {
                    checkNotNull(text)
                    val videoHistory = chat.turns.filterNot { it.answer.comments != null }
                    val prompt = if (clip.allParts && text.complete && (job.waitForComplete ||
                        Regex("总结|概括|归纳|综述|summari",RegexOption.IGNORE_CASE).containsMatchIn(job.question))) {
                        combinedSummary(clip.title,text,job.question,videoHistory,job.options.context,job.expanded) { body,room ->
                            job.options.writer(chat.id) { job.cancelled }.shrink(body,room)
                        }
                    } else QuestionPrompt.make(clip.title,text,job.question,videoHistory,job.options.context,job.expanded)
                    if (job.cancelled) return@execute
                    job.options.answer(prompt,chat.id) { job.cancelled }
                }
                if (job.cancelled) return@execute
                val turn = QuestionTurn(job.question,reply)
                val records = storage.submit<List<QuestionRecord>> {
                    if (job.cancelled) throw TaskCancelled()
                    history.append(clip,chat.id,turn)
                    history.list(clip.questionKey)
                }.get()
                main.post {
                    if (!v.jobs.current(job)) return@post
                    v.jobs.cancel(chat.id)
                    revision++
                    val current = v.s.conversation
                    val updated = if (current.id == chat.id && current.turns.size == chat.turns.size)
                        current.append(turn) else current
                    v.update(v.s.copy(conversation=updated,records=records))
                    if (settings.completionAlerts) notifications.result(chat.id,"回答已完成 · ${clip.title}",job.question.take(150),chat.turns.size+1)
                }
            } catch (e: Exception) {
                main.post { fail(v,job,if (e is ModelInputTooLong) "内容超出模型限制，请换用长上下文模型" else analysisFailure(e)) }
            }
        }
    }

    private fun fail(v: Video, job: QuestionJob, reason: String) {
        if (!v.jobs.current(job)) return
        job.waiting = false
        job.error = reason
        v.update()
    }
    fun stopAnswer() {
        val v = selected ?: return
        v.jobs.cancel(v.s.conversation.id)
        v.update()
    }

    fun changeChat(action: ChatAction, id: String? = null, name: String = "") {
        val v = selected ?: return
        val clip = v.s.clip ?: return
        if (v.s.changingChat && action != ChatAction.SWITCH) return
        v.target = null
        val removeOther = action == ChatAction.DELETE && id != null && id != v.s.conversation.id
        if (id != null && (action == ChatAction.DELETE || action == ChatAction.CLEAR)) {
            v.jobs.cancel(id)
            notifications.clear(id)
            settings.expand(id,false)
        }
        val link = v.s.link
        val stale = v.epochs.nextAnswer()
        v.update(v.s.copy(changingChat=true))
        storage.execute {
            val result = runCatching {
                val chat = if (removeOther) {
                    history.removeChat(clip,requireNotNull(id))
                    null
                } else history.select(clip,link,action,id,name)
                if (action == ChatAction.CLEAR || action == ChatAction.DELETE) runCatching { history.compactIfNeeded() }
                chat to history.list(clip.questionKey)
            }
            main.post {
                if (stale()) return@post
                result.onSuccess { (chat,records) ->
                    v.update(v.s.copy(conversation=chat ?: v.s.conversation,records=records,changingChat=false))
                }.onFailure {
                    v.update(v.s.copy(changingChat=false))
                    if (selected === v) android.widget.Toast.makeText(app,"这条对话已不可用",android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun recent(callback: (List<QuestionRecord>) -> Unit) {
        val stamp = ++recordVersion
        storage.execute {
            val records = runCatching { history.list() }.getOrDefault(emptyList())
            main.post { if (stamp == recordVersion) callback(records) }
        }
    }

    fun locate(session: String, callback: (QuestionRecord?) -> Unit) {
        val stamp = ++navigation
        storage.execute {
            val record = runCatching { history.record(session) }.getOrNull()
            main.post { if (stamp == navigation) callback(record) }
        }
    }

    fun forget(clip: Clip, callback: (List<QuestionRecord>) -> Unit) {
        videos.filter { it.resolved?.questionKey == clip.questionKey }.forEach {
            it.cancel()
            if (selected === it) selected = null
            videos.remove(it)
        }
        navigation++
        storage.execute {
            runCatching {
                val chats = history.list(clip.questionKey)
                history.forget(clip)
                chats.forEach { notifications.clear(it.id); settings.expand(it.id,false) }
                history.compactIfNeeded()
            }
        }
        changed()
        recent(callback=callback)
    }

    fun interrupt() {
        videos.toList().forEach { v ->
            if (v.s.extracting) stop(v)
            v.jobs.all.forEach { it.cancelled=true; it.error="后台运行时间已到，请重试" }
            v.update()
        }
    }

    fun leave() { navigation++; selected = null; changed() }
    fun trim() {
        videos.toList().forEach {
            it.extractor.trim()
            if (!it.active && selected !== it) { it.cancel(); videos.remove(it) }
        }
    }
}

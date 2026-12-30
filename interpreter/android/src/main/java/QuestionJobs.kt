package app.interpreter.bili

// Main thread owns the book. Workers see only the cancellation bit of their
// own request. A replacement in the same session must never revive an old job.
internal class QuestionJob(val chat: Conversation, val question: String, val options: QuestionOptions,
                          var started: Long, var waiting: Boolean, val expanded: Boolean = false,
                          val waitForComplete: Boolean = false, val comments: Boolean = false) {
    var preview: CommentReport? = null
    var progress = if (comments) "正在读取评论" else ""
    val token = Any()
    @Volatile var cancelled = false
    var error = ""
    fun accepts(text: VideoTranscript) = waiting && !cancelled && error.isEmpty() &&
        text.rows.isNotEmpty() && (!waitForComplete || text.complete)
}

internal class QuestionJobs {
    private val jobs = linkedMapOf<String,QuestionJob>()
    val active get() = jobs.values.count { it.error.isEmpty() }
    val all get() = jobs.values.toList()
    operator fun get(id: String) = jobs[id]
    fun start(job: QuestionJob) {
        check(jobs[job.chat.id]?.error?.isEmpty() != true)
        cancel(job.chat.id)
        jobs[job.chat.id] = job
    }
    fun cancel(id: String) { jobs.remove(id)?.cancelled = true }
    fun cancelWaiting() { all.filter { it.waiting }.forEach { cancel(it.chat.id) } }
    fun cancelAll() { jobs.keys.toList().forEach(::cancel) }
    fun current(job: QuestionJob) = jobs[job.chat.id] === job && !job.cancelled
    fun project(state: QuestionState): QuestionState {
        val job = jobs[state.conversation.id]
        return state.copy(asking=job?.question.orEmpty(),waiting=job?.waiting == true,
            commentJob=job?.comments==true,commentProgress=job?.progress.orEmpty(),commentPreview=job?.preview,
            waitForComplete=job?.waitForComplete == true,started=job?.started ?: 0L,error=job?.error.orEmpty(),
            deep=job?.options?.effort in setOf("high","max","xhigh"))
    }
}

internal data class QuestionTaskRow(val link: String, val clip: Clip?, val session: String?,
                                   val title: String, val detail: String, val token: Any)

internal fun answerPosition(turn: Int, count: Int): Int? =
    if (turn in 1..count) turn*2-1 else null

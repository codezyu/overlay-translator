package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class QuestionJobsTest {
    private val options = QuestionOptions(null,"","high",Recognition.OFF,null,QuestionContext(32000))
    private val chat = Conversation("first")
    private fun job(c: Conversation = chat, waiting: Boolean = false) =
        QuestionJob(c,"概括 ${c.id}",options,123,waiting)

    @Test fun commentsDoNotWaitForVideoAndStayWithTheirConversation() {
        val jobs=QuestionJobs()
        val state=QuestionState(clip=Clip("BVtest",10,"课程"),conversation=chat)
        assertFalse(state.canAsk)
        assertTrue(state.canSummarizeComments)
        val task=QuestionJob(chat,"评论总结",options,100,false,comments=true)
        jobs.start(task)
        task.progress="正在分类 2/3"
        val pending=jobs.project(state)
        assertTrue(pending.commentJob && pending.busy)
        assertFalse(pending.canSummarizeComments)
        assertEquals(task.progress,pending.commentProgress)
        assertFalse(jobs.project(state.copy(conversation=Conversation("second"))).commentJob)
        jobs.cancelWaiting()
        assertEquals(1,jobs.active)
        assertTrue(jobs.current(task))
        task.error="需要重试"
        val failure=jobs.project(state)
        assertTrue(failure.commentJob && failure.canSummarizeComments)
        val retry=QuestionJob(chat,"评论总结",options,200,false,comments=true)
        jobs.start(retry)
        assertTrue(task.cancelled)
        jobs.cancel(chat.id)
        assertFalse(jobs.current(retry))
        assertEquals(0,jobs.active)
    }

    @Test fun switchingVideoDoesNotCancelAnEarlierReplyOrLeakItsProgress() {
        val first = QuestionJobs()
        val second = QuestionJobs()
        val task = job()
        first.start(task)
        val state = QuestionState(conversation=chat)
        val pending = first.project(state)
        assertTrue(pending.busy && pending.deep)
        assertEquals(123L,pending.started)
        assertFalse(second.project(pending).busy)
        assertTrue(first.current(task))
        second.cancelAll()
        assertTrue(first.current(task))
    }

    @Test fun otherChatCanFinishFirstWithoutClearingWaitingQuestion() {
        val jobs = QuestionJobs()
        val first = job(waiting=true)
        val other = job(Conversation("second"))
        jobs.start(first)
        jobs.start(other)
        assertEquals(2,jobs.active)
        assertEquals(other.question,jobs.project(QuestionState(conversation=other.chat)).asking)
        jobs.cancel(other.chat.id)
        assertEquals(1,jobs.active)
        assertTrue(jobs.project(QuestionState(conversation=chat)).waiting)
        assertFalse(jobs.current(other))
        assertTrue(jobs.current(first))
    }

    @Test fun cancelDeleteAndRetryInvalidateStaleCallbacks() {
        val jobs = QuestionJobs()
        val prior = job()
        jobs.start(prior)
        assertThrows(IllegalStateException::class.java) { jobs.start(job()) }
        prior.error = "网络中断"
        assertEquals(0,jobs.active)
        val next = job()
        jobs.start(next)
        assertTrue(prior.cancelled)
        assertFalse(jobs.current(prior))
        assertTrue(jobs.current(next))
        jobs.cancelAll()
        assertFalse(jobs.current(next))
        assertTrue(jobs.all.isEmpty())
    }

    @Test fun notificationAddressesAnAnswerEvenAfterMoreTurnsArrive() {
        assertEquals(1,answerPosition(1,6))
        assertEquals(5,answerPosition(3,6))
        assertNull(answerPosition(0,6))
        assertNull(answerPosition(1,0))
        assertNull(answerPosition(4,3))
    }

    @Test fun cancellingExtractionOnlyCancelsQuestionsStillWaitingForText() {
        val jobs = QuestionJobs()
        val waiting = job(waiting=true)
        val running = job(Conversation("other"))
        jobs.start(waiting)
        jobs.start(running)
        jobs.cancelWaiting()
        assertTrue(waiting.cancelled)
        assertTrue(jobs.current(running))
        assertEquals(1,jobs.active)
    }

    @Test fun fullSpeechCacheIncludesSilenceAndRejectsGaps() {
        val length = FAST_SLOT*2+1
        val hit = completeTranscript(length,{ false }) { if (it == 0) listOf(Cue(0,100,"hi")) else emptyList() }
        assertTrue(hit!!.complete)
        assertEquals(length,hit.covered)
        assertEquals("hi",hit.rows.single().text)
        assertNull(completeTranscript(length,{ false }) { if (it == 1) null else emptyList() })
        assertThrows(TaskCancelled::class.java) { completeTranscript(length,{ true }) { emptyList() } }
    }

    @Test fun wholeVideoSummaryWaitsForCompletionAndFiresOnlyOnce() {
        val pending = QuestionJob(chat,"总结要点",options,0,true,waitForComplete=true)
        val section = VideoTranscript(listOf(Cue(0,100,"内容")),"原声",100,200,false,listOf(0L..99L))
        val full = section.copy(covered=200,complete=true,ranges=listOf(0L..199L))
        assertTrue(job(waiting=true).accepts(section))
        assertFalse(pending.accepts(section))
        assertFalse(pending.accepts(full.copy(rows=emptyList())))
        assertTrue(pending.accepts(full))
        pending.waiting = false
        assertFalse(pending.accepts(full))
    }

    @Test fun queuedSummaryKeepsItsModeWhenSwitchingChatsAndCanBeCancelled() {
        val pending = QuestionJob(chat,"总结要点",options,0,true,waitForComplete=true)
        val jobs = QuestionJobs()
        jobs.start(pending)
        assertFalse(jobs.project(QuestionState()).waitForComplete)
        assertTrue(jobs.project(QuestionState(conversation=chat)).waitForComplete)
        jobs.cancel(chat.id)
        assertFalse(pending.accepts(VideoTranscript(listOf(Cue(0,100,"ok")),"字幕",100,100,true,listOf(0L..99L))))
    }
}

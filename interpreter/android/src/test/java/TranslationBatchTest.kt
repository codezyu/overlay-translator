package app.interpreter.bili

import java.io.EOFException
import java.net.SocketTimeoutException
import org.json.JSONException
import org.junit.Assert.*
import org.junit.Test

class TranslationBatchTest {
    @Test fun pausedWithAnOpenTailStillRequestsOnlyTheNextSlot() {
        val end = contiguousEnd(booleanArrayOf(true,false,false),mapOf(0 to 22_502L),FAST_SLOT,0,90_000)
        val pacer = BatchPacer()
        for (paused in listOf(false,true)) {
            assertEquals(FAST_SLOT,pacer.target(end,paused,1.0,0.0))
            assertEquals(FAST_SLOT,pacer.target((end-22_657).coerceAtLeast(0),paused,1.0,0.0))
            assertEquals(FAST_SLOT,pacer.target(45_000,paused,2.0,0.0))
        }
        assertEquals(300_000L,pacer.target(end,true,1.0,0.0,waitAll=true))
        assertEquals(300_000L,pacer.target(120_000,true,1.0,0.0))
    }

    @Test fun firstWindowPublishesWithoutWaitingForTheOther58Rows() {
        for (failure in listOf(SocketTimeoutException(),EOFException(),JSONException("bad"),InvalidTranslation(Exception()))) {
            val calls = mutableListOf<Pair<Int,Int>>()
            val retries = mutableListOf<BatchRetry>()
            val result = requestBatch(60,{false},{ retries.add(it) },firstWindow=2) { a,b ->
                calls.add(a to b)
                if (b == 60) throw failure
                (a until b).toList()
            }
            assertEquals(listOf(0 to 60,0 to 2),calls)
            assertEquals(listOf(0,1),result.rows)
            assertTrue(result.retried)
            assertTrue(retries.single().label().contains("2 / 60"))
            assertTrue(retries.single().label().contains(analysisFailure(failure)))
        }
    }

    @Test fun partialRetryNeverPublishesHalfAWindow() {
        val result = requestBatch(60,{false},{},firstWindow=5) { a,b ->
            if (b-a>2) emptyList() else (a until b).toList()
        }
        assertEquals((0..4).toList(),result.rows)
        val full = requestBatch(60,{false},{fail()},firstWindow=5) { a,b -> (a until b).toList() }
        assertEquals((0..59).toList(),full.rows)
        assertFalse(full.retried)
        assertThrows(InvalidTranslation::class.java) {
            requestBatch<Int>(60,{false},{},firstWindow=2) { _,_ -> emptyList() }
        }
    }

    @Test fun permanentFailuresAndSeeksDoNotFanOut() {
        var calls = 0
        for (failure in listOf(IllegalStateException("认证失败"),IllegalStateException("服务限流"))) {
            assertSame(failure,runCatching {
                requestBatch<Int>(60,{false},{fail()},2) { _,_ -> calls++; throw failure }
            }.exceptionOrNull())
        }
        var stale = false
        assertThrows(TaskCancelled::class.java) {
            requestBatch(60,{stale},{fail()},2) { a,b -> calls++; stale=true; (a until b).toList() }
        }
        assertEquals(3,calls)
    }

    @Test fun retriesRetainContextAndGapAcrossTheCut() {
        val rows = (0..59).map { Cue(it*1000L,it*1000L+750,"原文$it") }
        val request = TranslationBatch(rows,listOf("前句与译文"),listOf("后句"))
        assertEquals(listOf("前句与译文"),request.left(0))
        assertEquals(listOf("原文0","原文1"),request.left(2).takeLast(2))
        assertEquals("原文2",request.right(2).first())
        assertEquals(24,request.right(2).size)
        assertEquals(listOf("后句"),request.right(60))
        assertEquals(listOf(250L,250L),request.gaps(0,2))
    }

    @Test fun recoveryLimitsSubsequentAttemptsThenGrows() {
        val pacer = BatchPacer()
        fun target() = pacer.target(240_000,true,1.0,0.0)
        assertEquals(300_000L,target())
        pacer.completed(300_000,30_000,4_000,true)
        assertEquals(120_000L,target())
        pacer.completed(120_000,120_000,10_000,false)
        assertEquals(300_000L,target())
        assertEquals(30_000,batchTimeout(true,0,1.0))
        assertEquals(45_000,batchTimeout(true,120_000,2.0))
        assertEquals(180_000,batchTimeout(false,0,1.0))
    }

    @Test fun openEndNeedsNoSeparateToneOrBrokenUtterance() {
        val head = Cue(22_502,30_000,"我还想",Reading(openEnd=true))
        val rendered = listOf(RenderedCue(head.text,head.text,false))
        assertEquals(listOf(head),combinedTones(listOf(head),rendered))
        val timeline = ScriptTimeline(90_000,slot=FAST_SLOT)
        timeline.publish(0,listOf(head))
        assertFalse(timeline.ready(22_657))
        val next = listOf(Cue(30_102,31_300,"问一句。"))
        timeline.preview(1,next)
        assertTrue(timeline.ready(22_657))
        assertEquals(listOf("我还想","问一句。"),timeline.view(22_657)!!.lines)
        timeline.publish(1,next.map { it.copy(reading=Reading(tone="gentle")) })
        assertEquals(2,timeline.view(22_657)!!.lines.size)
    }
}

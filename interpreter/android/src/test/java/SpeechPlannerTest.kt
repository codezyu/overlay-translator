package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class SpeechPlannerTest {
    private val t = Track("中文",longArrayOf(0,3000,3000,6000,8000,9000),listOf("那么，","接着说。","换人。"))
    private val ready = setOf(0,1,2)

    @Test fun spreadSlackOnlyAcrossContinuousSpeech() {
        val q = SpeechQueue(t.bounds,0,0)
        val plan = SpeechPlanner()
        for (i in ready) plan.measured(t,i,i,2000)
        assertTrue(plan.plan(t,q,emptyMap(),ready,null,0))
        assertEquals(2,q.plannedLines)
        assertEquals(.94f,q.speed(2000,1.0),.001f)
        plan.completed(t,0,2000)
        q.advance()
        assertTrue(plan.plan(t,q,emptyMap(),ready,intArrayOf(0,0,1),2200))
        assertFalse(plan.plan(t,q,emptyMap(),ready,intArrayOf(0,1,1),2200))
        plan.completed(t,1,5000)
        q.advance()
        assertFalse(plan.plan(t,q,emptyMap(),ready,null,7900))
        assertTrue(plan.plan(t,q,emptyMap(),ready,null,8000))
    }

    @Test fun plannerResetsAfterSeekAndDoesNotWaitForFutureAudio() {
        val q = SpeechQueue(t.bounds,1,2300)
        val plan = SpeechPlanner()
        plan.measured(t,1,1,2400)
        assertFalse(plan.plan(t,q,emptyMap(),setOf(1),null,2300))
        assertTrue(plan.plan(t,q,emptyMap(),setOf(1),null,3000))
        assertEquals(1,q.plannedLines)
    }
}

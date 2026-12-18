package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class CombinedTranslationTest {
    @Test fun sameModelAndActualTranslationOnly() {
        val options = DubbingOptions(service=TextService.GO,model="one",split=AnalysisMode.GO)
        assertTrue(options.combineSplit(false))
        assertFalse(options.combineSplit(true))
        assertTrue(options.copy(polish=true).combineSplit(true))
        assertFalse(options.copy(splitModel="two").combineSplit(false))
        assertFalse(options.copy(split=AnalysisMode.RULE).combineSplit(false))
        assertFalse(options.copy(service=TextService.CUSTOM).combineSplit(false))
    }

    @Test fun joinedAnswerKeepsSpeechTextAndTimestamps() {
        val answer = parseRendered(listOf("I use","ChatGPT"),
            """{"0":{"text":"我会用","end":false},"1":{"text":"ChatGPT","read":{"ChatGPT":"恰特吉皮提"},"end":true,"punct":"。"}}""",false)
        val lines = answer.mapIndexed { i,r -> Cue(i*500L,i*500L+450,r.text,spoken=r.spoken) }
        val plan = combinedPlan(lines,answer)!!
        assertTrue(plan[0].reading.join)
        assertEquals("ChatGPT。",plan[1].text)
        assertEquals("恰特吉皮提。",plan[1].spoken)
        assertEquals(950L,plan[1].end)
        assertNull(combinedPlan(lines,answer.take(1)))
        assertNull(combinedPlan(lines,answer.map { it.copy(end=false) }))
        assertNull(combinedPlan(lines,answer.map { it.copy(end=null) }))
        assertNull(combinedPlan(lines,answer.map { it.copy(punct="invalid") }))
    }
}

package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class CombinedTranslationTest {
    @Test fun carryAcrossMinutesOnceAndRespectSpeakerAndGap() {
        val first = combinedPlan(listOf(Cue(58900,60000,"我们可以")),listOf(RenderedCue("我们可以","我们可以",false)),true)!!
        assertTrue(first.single().reading.openEnd)
        val timeline = ScriptTimeline(120000)
        timeline.publish(0,first)
        assertTrue(timeline.view(59000)!!.lines.isEmpty())
        assertFalse(timeline.ready(59000))
        assertTrue(timeline.ready(58000))
        timeline.publish(1,listOf(Cue(60100,61500,"一起完成。",Reading(continues=true))))
        val track = timeline.view(59000)!!
        assertEquals(listOf("我们可以","一起完成。"),track.lines)
        assertEquals(1,track.sentenceEnd(0,intArrayOf(1,1)))
        assertEquals(0,track.sentenceEnd(0,intArrayOf(0,1)))
        assertEquals(0,track.copy(bounds=longArrayOf(58900,60000,62000,63500)).sentenceEnd(0,null))
        assertEquals(0,track.copy(readings=listOf(first.single().reading,Reading(continues=false))).sentenceEnd(0,null))
    }

    @Test fun onlyCompletedPrefixIsVisibleUntilNextBatch() {
        val timeline = ScriptTimeline(120000)
        val first = Cue(52000,53000,"开头。")
        val tail = Cue(58000,60000,"他们会",Reading(openEnd=true))
        timeline.publish(0,listOf(first,tail))
        assertEquals(listOf("开头。"),timeline.view(52000)!!.lines)
        timeline.publish(0,listOf(first,tail.copy(text="他们将")))
        assertFalse(timeline.ready(59000))
        timeline.publish(1,listOf(Cue(60000,62000,"完成任务。",Reading(openEnd=true))))
        assertTrue(timeline.ready(59000))
        assertEquals(listOf("开头。","他们将","完成任务。"),timeline.view(59000)!!.lines)
    }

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

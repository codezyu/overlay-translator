package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GoAnalysisTest {
    private val cues = listOf(Cue(0,500,"你觉得"),Cue(520,1200,"可行吗"),Cue(1250,1800,"当然"))
    private val ends = JSONArray("""[{"end":1,"punct":"？"},{"end":2,"punct":"。"}]""")
    @Test fun catalogOmitsNonChatEntries() {
        val catalog = goCatalog("""{"data":[{"id":"test","name":"Test","type":"chat"},{"id":"vec","type":"embedding"},{"id":"test"}]}""")
        assertEquals(listOf(GoModel("test","Test")),catalog)
    }
    @Test fun preservesOldSettingsAndDistinctModels() {
        val old = JSONObject(OptionsCodec.encode(DubbingOptions()))
        listOf("split","tone","splitModel","toneModel").forEach { old.remove(it) }
        val restored = OptionsCodec.decode(old.toString())
        assertFalse(restored.analyzing)
        val options = restored.copy(split=AnalysisMode.GO,tone=AnalysisMode.GO,splitModel="a",toneModel="b",
            profiles=mapOf(TextService.GO to ServiceProfile("default","go-key")))
        val decoded = OptionsCodec.decode(OptionsCodec.encode(options))
        assertEquals("a",decoded.sentenceId)
        assertEquals("b",decoded.toneId)
        assertEquals("go-key",decoded.goProfile.key)
        assertEquals("default",decoded.copy(toneModel="").toneId)
        assertEquals(TextService.OFF,decoded.service)
    }
    @Test fun joinsOnlyInsideKnownSpeakerAndSupportsMidSentenceSeek() {
        val planned = sentencePlan(cues,ends)
        val t = Track("zh",longArrayOf(0,500,520,1200,1250,1800),planned.map { it.text },planned.map { it.reading })
        assertEquals(listOf("你觉得","可行吗？","当然。"),t.lines)
        assertEquals(1,t.sentenceEnd(0,null))
        assertEquals(1,t.sentenceEnd(0,intArrayOf(2,2,3)))
        assertEquals(0,t.sentenceEnd(0,intArrayOf(2,3,3)))
        assertEquals(0,t.sentenceEnd(0,intArrayOf(-1,-1,-1)))
        assertEquals(1,t.sentenceEnd(1,null))
        val q = SpeechQueue(t.bounds,0,0)
        q.prepare(1,Reading())
        q.advance()
        assertEquals(2,q.next)
        assertFalse(q.due(1200))
        assertEquals(1,SpeechQueue(t.bounds,1,700).next)
    }
    @Test fun rulesRespectTimeAndSentenceLimits() {
        assertTrue(sentencePlan(cues)[0].reading.join)
        assertFalse(sentencePlan(listOf(cues[0],Cue(2500,3000,"之后")))[0].reading.join)
        assertFalse(sentencePlan(listOf(cues[0].copy(text="真的吗？"),cues[1]))[0].reading.join)
        assertTrue(runCatching { sentencePlan(cues,JSONArray("""[{"end":1}]""")) }.isFailure)
        assertTrue(runCatching { sentencePlan(cues,JSONArray("""[{"end":2,"punct":"改写"}]""")) }.isFailure)
    }
    @Test fun toneHintsNeverBecomeSpokenText() {
        val lines = sentencePlan(cues,ends)
        val data = JSONObject("""{"1":{"tone":"question","speed":0.2,"pauseMs":900},"2":{"tone":"serious","speed":1.1,"pauseMs":0}}""")
        val result = applyTones(lines,data)
        assertEquals(lines.map { it.text },result.map { it.text })
        assertEquals(Reading(false,"question",0.85,600),result[1].reading)
        assertEquals(0,result[0].reading.pause)
        assertTrue(runCatching { applyTones(lines,JSONObject()) }.isFailure)
    }
    @Test fun reservePauseOnlyWhenTheOriginalGapIsShort() {
        val q = SpeechQueue(longArrayOf(0,1000,1000,2000),0,0)
        q.prepare(0,Reading(pause=200))
        assertEquals(1.25f,q.speed(1000,1.0),0.001f)
        val spare = SpeechQueue(longArrayOf(0,1000,1400,2000),0,0)
        spare.prepare(0,Reading(pause=200))
        assertEquals(1f,spare.speed(1000,1.0),0.001f)
        spare.prepare(0,Reading(speed=0.9))
        assertEquals(0.9f,spare.speed(700,1.0),0.001f)
        assertEquals(1.35f,spare.speed(700,1.0,3000),0.001f)
    }
}

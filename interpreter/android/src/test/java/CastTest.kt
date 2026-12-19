package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class CastTest {
    private val packs = VoicePackCatalog.packs
    private val male = RoleVoice("fanchen-wnj",0)
    private val melo = RoleVoice("melo-zh-en",0)
    private val baker = RoleVoice("matcha-zh-baker",0)

    @Test fun validatePersistAndRestore() {
        val config = CastConfig(CastMode.BOTH,3,3,"FMF","访谈","model",mapOf(0 to "主持人"))
        assertEquals(config,CastConfig.decode(config.encode()))
        assertEquals(CastConfig(),CastConfig.decode("{}"))
        assertTrue(runCatching { CastConfig(min=2,max=4,types="MF") }.isFailure)
        assertTrue(runCatching { CastConfig(max=13) }.isFailure)
    }

    @Test fun distinctRecommendedVoicesPreserveManualChoice() {
        val cfg = CastConfig(min=3,max=3,types="FMF")
        val ids = listOf(0,1,2)
        val plan = castVoices(ids,packs,baker,emptyMap(),cfg)
        assertEquals(mapOf(0 to baker,1 to male,2 to melo),plan)
        val manual = castVoices(ids,packs,baker,mapOf(2 to baker),cfg)
        assertEquals(melo,manual[0])
        assertEquals(baker,manual[2])
        assertNull(castVoices(ids,packs.filter { it.voiceType() != VoiceType.M },null,emptyMap(),cfg)[1])
        assertEquals(2,castVoices(ids,packs,null,emptyMap(),cfg.copy(types="MMF")).values.take(2).distinct().size)
        assertTrue(packs.first { it.id == male.packId }.let { it.vitsFile in it.required && it.recommended })
    }

    @Test fun weakEvidenceDoesNotInventSpeakers() {
        val cfg = CastConfig(CastMode.BOTH,2,4)
        val local = intArrayOf(0,0,0,-1)
        val hints = listOf(null,CastHint(1,94,"嘉宾"),CastHint(3,86,""),CastHint(2,20,""))
        assertArrayEquals(intArrayOf(0,1,0,-1),resolveCast(cfg,local,hints))
        assertArrayEquals(local,resolveCast(cfg,local,List(4) { null }))
        assertArrayEquals(IntArray(4),resolveCast(CastConfig(max=1),local,hints))
    }

    @Test fun matchExistingRolesEvenIfLocalOrderIsReversed() {
        val cfg = CastConfig(CastMode.BOTH,2,2,"FM")
        val hints = listOf(CastHint(1,99,"嘉宾"),CastHint(0,98,"主持人"),null,null)
        assertArrayEquals(intArrayOf(1,0,1,0),resolveCast(cfg,intArrayOf(0,1,0,1),hints))
    }

    @Test fun rejectInventedIdsAndInvalidConfidence() {
        val cues = listOf(Cue(100,500,"你好"))
        fun parse(id: Int, score: Int) = readHints(JSONObject("""{"roles":[{"i":0,"role":$id,"confidence":$score}]}"""),cues,2)
        assertEquals(1,parse(2,99).values.single().id)
        assertTrue(runCatching { parse(3,99) }.isFailure)
        assertTrue(runCatching { parse(2,101) }.isFailure)
    }

    @Test fun pronunciationSurvivesPlanningAndDisplayStaysUnchanged() {
        val result = parseRendered(listOf("I use ChatGPT","Hello"),
            """{"0":{"text":"我用 ChatGPT","read":{"ChatGPT":"恰特吉皮提","我":"坏"}},"1":"你好"}""",false)
        assertEquals("我用 ChatGPT",result.first().text)
        assertEquals("我用 恰特吉皮提",result.first().spoken)
        assertEquals("你好",result.last().spoken)
        val lines = sentencePlan(listOf(Cue(0,300,result.first().text,spoken=result.first().spoken)),
            org.json.JSONArray("""[{"end":0,"punct":"。"}]"""))
        val timeline = ScriptTimeline(1000)
        timeline.publish(0,lines)
        val track = timeline.view(0)!!
        assertEquals("我用 ChatGPT。",track.lines.first())
        assertEquals("我用 恰特吉皮提。",track.spoken(0))
    }
}

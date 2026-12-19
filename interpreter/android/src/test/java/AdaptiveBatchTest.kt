package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class AdaptiveBatchTest {
    @Test fun startupAndPlaybackDeadlines() {
        val pacer = BatchPacer()
        val tiers = listOf(0L,30_000,60_000,180_000,300_000)
        assertEquals(listOf(30_000L,60_000,120_000,300_000,600_000),
            tiers.map { pacer.target(it,false,1.0,0.0) })
        pacer.measure(300_000,60_000)
        assertEquals(300_000L,pacer.target(120_000,false,1.0,0.0))
        assertEquals(120_000L,pacer.target(120_000,false,2.0,0.0))
        assertEquals(60_000L,pacer.target(120_000,false,1.0,1.0))
        pacer.measure(30_000,60_000,true)
        assertEquals(30_000L,pacer.target(120_000,false,1.0,0.0))
        assertEquals(30_000L,pacer.target(120_000,true,1.0,0.0))
        assertEquals(300_000L,pacer.target(120_000,true,1.0,0.0,waitAll=true))
        assertEquals(30_000L,pacer.target(0,true,1.0,0.0))
    }

    @Test fun gapsHeldSentencesAndSeeks() {
        val done = booleanArrayOf(true,true,false,true,true)
        assertEquals(60_000L,contiguousEnd(done,emptyMap(),FAST_SLOT,12_000,148_000))
        assertEquals(54_500L,contiguousEnd(done,mapOf(1 to 54_500L),FAST_SLOT,12_000,148_000))
        assertEquals(62_000L,contiguousEnd(done,emptyMap(),FAST_SLOT,62_000,148_000))
        assertEquals(148_000L,contiguousEnd(done,emptyMap(),FAST_SLOT,93_000,148_000))
        val timeline = ScriptTimeline(148_000,slot=FAST_SLOT)
        timeline.publish(0,listOf(Cue(0,3000,"第一句")))
        timeline.publish(2,listOf(Cue(61000,62000,"第三句")))
        assertTrue(timeline.ready(29999))
        assertFalse(timeline.ready(30000))
        assertEquals(listOf("第三句"),timeline.view(61000)!!.lines)
        timeline.publish(1,emptyList())
        assertEquals(listOf("第一句","第三句"),timeline.view(0)!!.lines)
    }

    @Test fun retriesPreserveOrderAndStopOnPermanentError() {
        val attempts = mutableListOf<Int>()
        val ids = requestBatch(75,{false},{ attempts.add(it.count) }) { start,end ->
            if (end-start > 38) throw java.net.SocketTimeoutException()
            if (start == 0 && end == 37) emptyList() else (start until end).toList()
        }
        assertEquals((0 until 75).toList(),ids.rows)
        assertTrue(ids.retried)
        assertEquals(listOf(75,37),attempts)
        var calls = 0
        val result = runCatching { requestBatch<Int>(75,{false},{}) { _,_ ->
            calls++
            error("授权失败")
        } }
        assertTrue(result.isFailure)
        assertEquals(1,calls)
        assertTrue(runCatching { requestBatch<Int>(8,{true},{}) { _,_ -> error("unexpected") } }
            .exceptionOrNull() is TaskCancelled)
    }

    @Test fun effortIsBoundToProfileAndModel() {
        val catalog = goCatalog("""{"data":[{"id":"m","capabilities":{"reasoning":{"toggle":true,"effort":["low","high","default","low"]}}}]}""")
        assertEquals(listOf("none","low","high"),catalog.single().efforts)
        val item = ServiceConfig("a","翻译",ServiceKind.GO,"test","m",effort="low")
        val directory = ServiceDirectory.decode(ServiceDirectory(listOf(item,item.copy(id="b",effort="high"))).encode())
        val options = directory.resolve(DubbingOptions(routes=TaskRoutes(translation="a",go=mapOf(PromptTask.REVIEW to "b"))))
        assertEquals("low",options.goProfile.effortFor("m"))
        assertEquals("high",options.account(PromptTask.REVIEW).effortFor("m"))
        assertFalse(JSONObject().withEffort(options.goProfile.effortFor("other")).has("reasoning_effort"))
        assertEquals("low",JSONObject().withEffort("low").getString("reasoning_effort"))
        assertNotEquals(options.routeTag(PromptTask.TRANSLATE),options.copy(goEffort="high").routeTag(PromptTask.TRANSLATE))
    }

    @Test fun mergedProsodyUsesValidatedPlaybackHints() {
        val settings = DubbingOptions(service=TextService.GO,model="same",split=AnalysisMode.GO,tone=AnalysisMode.GO)
        assertTrue(settings.combineTone(false))
        assertFalse(settings.copy(toneModel="other").combineTone(false))
        val rows = parseRendered(listOf("Right?"),
            """{"0":{"text":"对吧？","end":true,"tone":"question","speed":1.05,"pauseMs":230}}""",false)
        val lines = listOf(Cue(0,500,"对吧？"))
        val r = combinedTones(lines,rows)!!.single().reading
        assertEquals("question",r.tone)
        assertEquals(230,r.pause)
        assertNull(combinedTones(lines,listOf(rows.single().copy(prosody=null))))
    }
}

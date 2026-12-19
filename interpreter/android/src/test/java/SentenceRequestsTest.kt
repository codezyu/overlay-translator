package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SentenceRequestsTest {
    private val task = DubbingOptions(service=TextService.GO,model="read",textKey="fixture",
        split=AnalysisMode.GO,tone=AnalysisMode.GO,splitModel="read",toneModel="read",
        routes=TaskRoutes(translation="a",go=mapOf(PromptTask.SPLIT to "b",PromptTask.TONE to "b")))
    private val lines = listOf(Cue(0,600,"你用",spoken="你用"),Cue(650,1400,"AI",spoken="诶艾"))
    private val pair = """{"continues":true,"sentences":[{"end":1,"punct":"？","tone":"question","speed":0.92,"pauseMs":150}]}"""

    @Test fun sameAnalysisRouteMayBeCombinedEvenIfTranslationUsesAnotherAccount() {
        assertFalse(task.combineSplit(false))
        assertFalse(task.combineTone(false))
        assertTrue(task.pairAnalysis())
        assertTrue(task.runtimeRoute().contains("断句与语气合并"))
        assertTrue(task.runtimeRoute(true).contains("已有中文字幕"))
        assertFalse(task.copy(tone=AnalysisMode.OFF).pairAnalysis())
        assertFalse(task.copy(split=AnalysisMode.RULE).pairAnalysis())
        assertFalse(task.copy(toneModel="other").pairAnalysis())
        val a = ServiceProfile("read","fixture","high")
        for (b in listOf(a.copy(key="other"),a.copy(effort="low"))) {
            assertFalse(task.copy(accounts=mapOf(PromptTask.TONE to a,PromptTask.SPLIT to b)).pairAnalysis())
        }
        val different = task.copy(routes=TaskRoutes("a",go=mapOf(PromptTask.SPLIT to "b",PromptTask.TONE to "c")))
        assertFalse(different.pairAnalysis())
        assertTrue(different.runtimeRoute().contains("独立语气"))
    }

    @Test fun directAnswerIsOptInAndRestoresTheOriginalEffortOnBothRoutes() {
        val a = ServiceConfig("a","对话",ServiceKind.GO,"key-a",QUICK_FLASH,effort="high")
        val b = a.copy(id="b",model="other",key="key-b",effort="max")
        val dir = ServiceDirectory(listOf(a,b))
        val initial = dir.resolve(task.copy(splitModel=QUICK_FLASH,toneModel=QUICK_FLASH))
        val legacy = JSONObject(TaskOptionsCodec.encode(initial)).apply { remove("quickDubbing") }
        val normal = TaskOptionsCodec.decode(legacy.toString(),dir)
        assertFalse(normal.quickDubbing)
        assertEquals("high",normal.requestEffort(PromptTask.TRANSLATE,QUICK_FLASH))
        val quick = TaskOptionsCodec.decode(TaskOptionsCodec.encode(normal.copy(quickDubbing=true)),dir)
        assertEquals(normal,quick.copy(quickDubbing=false))
        assertEquals("high",quick.goProfile.effort)
        assertEquals("max",quick.account(PromptTask.SPLIT).effort)
        assertEquals("key-a",quick.textKey)
        assertEquals("key-b",quick.account(PromptTask.TONE).key)
        assertFalse(quick.combineSplit(false))
        assertTrue(quick.pairAnalysis())
        assertTrue(quick.runtimeRoute().contains("快速配音已开启"))
        for (t in listOf(PromptTask.TRANSLATE,PromptTask.POLISH,PromptTask.SPLIT,PromptTask.TONE)) {
            assertEquals("none",quick.requestEffort(t,QUICK_FLASH))
            assertNotEquals(normal.routeTag(t),quick.routeTag(t))
            assertEquals("none",JSONObject().withEffort(quick.requestEffort(t,QUICK_FLASH)).getString("reasoning_effort"))
        }
        for (t in listOf(PromptTask.CAST,PromptTask.REVIEW)) {
            assertEquals("high",quick.requestEffort(t,QUICK_FLASH))
            assertEquals(normal.routeTag(t),quick.routeTag(t))
        }
        assertEquals("max",quick.copy(toneModel="other").requestEffort(PromptTask.TONE,"other"))
        assertFalse(quick.copy(service=TextService.CUSTOM).quickFor(PromptTask.TRANSLATE))
        assertFalse(quick.copy(model="other").quickFor(PromptTask.TRANSLATE))
        assertFalse(quick.copy(model="$QUICK_FLASH-fast").quickFor(PromptTask.TRANSLATE))
        assertFalse(quick.copy(model="other").quickFor(PromptTask.TONE))
    }

    @Test fun jointAnalysisPreservesBothChosenPromptsAndDoesNotPrescribeBoundaries() {
        fun profile(value: String) = PromptProfile("自选",mapOf("自选" to value))
        val o = task.copy(prompts=mapOf(PromptTask.SPLIT to profile("换气时分句"),
            PromptTask.TONE to profile("声音轻柔")))
        val prompt = o.sentenceInstruction(true)
        assertTrue(prompt.contains("换气时分句") && prompt.contains("声音轻柔"))
        assertFalse(o.sentenceInstruction(false).contains("声音轻柔"))
        val input = JSONObject(analysisInput(lines,listOf("上文"),listOf("下文"),includeEnds=false))
        assertEquals("上文",input.getJSONArray("before").getString(0))
        assertEquals("下文",input.getJSONArray("after").getString(0))
        assertFalse(input.getJSONArray("cues").getJSONObject(0).has("end"))
        assertEquals(50,input.getJSONArray("cues").getJSONObject(0).getInt("gapMs"))
        assertTrue(JSONObject(analysisInput(lines,emptyList(),emptyList())).getJSONArray("cues")
            .getJSONObject(0).has("end"))
    }

    @Test fun pairedResultMatchesSeparateStagesAndPreservesPronunciation() {
        val both = decodeSentences(lines,JSONObject(pair),false,true)
        val split = decodeSentences(lines,JSONObject(pair),false,false)
        assertNull(split.toned)
        assertEquals(split.lines,both.lines)
        val tone = JSONObject().put("1",JSONObject(pair).getJSONArray("sentences").getJSONObject(0))
        assertEquals(applyTones(split.lines,tone),both.toned)
        val read = both.toned!!
        assertEquals("AI？",read[1].text)
        assertEquals("诶艾？",read[1].spoken)
        assertEquals(true,read[0].reading.continues)
        assertEquals(0,read.first().reading.pause)
        assertEquals(150,read.last().reading.pause)
        assertTrue(read.all { it.reading.tone == "question" && it.reading.speed == 0.92 })
        assertEquals(lines.map { it.start to it.end },read.map { it.start to it.end })
    }

    @Test fun onlyMissingToneIsRetriedAndUnfinishedTextStaysOpen() {
        for (s in listOf(pair.replace("question","unknown"),pair.replace("speed","other"))) {
            val decoded = decodeSentences(lines,JSONObject(s),false,true)
            assertTrue(decoded.valid)
            assertTrue(decoded.lines.first().reading.join)
            assertNull(decoded.toned)
        }
        val empty = JSONObject("""{"sentences":[]}""")
        val open = decodeSentences(lines,empty,true,true)
        assertEquals(0,unfinishedFrom(open.toned!!))
        assertThrows(IllegalArgumentException::class.java) { decodeSentences(lines,empty,false,true) }
        assertThrows(IllegalArgumentException::class.java) {
            decodeSentences(lines,JSONObject(pair.replace("\"end\":1","\"end\":9")),true,true)
        }
    }

    @Test fun downstreamUsesBothRawNeighboursAndOverlapsTheHeadWithoutOvertakingIt() {
        val later = CountDownLatch(2)
        val calls = AtomicInteger()
        val prepared = AtomicInteger()
        GoScriptQueue<Int>().use { q ->
            val first = q.receive(10,4,{
                calls.incrementAndGet()
                // 12 and 13 can finish both stages even while 10 blocks 11.
                check(later.await(3,TimeUnit.SECONDS))
                10
            },follow={ slot ->
                { left,row,cancelled ->
                    check(!cancelled() && left == slot-1 && row == slot)
                    if (slot >= 12) later.countDown()
                    prepared.incrementAndGet()
                    row+100
                }
            }) { slot -> { _ -> calls.incrementAndGet(); slot } }
            assertEquals(10,first)
            for (n in 11..13) {
                assertEquals(n+100,q.receive(n,1,{ error("already translated") }) { error("no more work") })
            }
            assertEquals(4,calls.get())
            assertEquals(3,prepared.get())
            assertEquals(0,q.pending)
        }
    }

    @Test fun aFailedPredecessorPreventsAnalysisAndDoesNotHideTheOriginalError() {
        val calls = AtomicInteger()
        val arrived = CountDownLatch(1)
        GoScriptQueue<Int>().use { q ->
            val failure = assertThrows(IllegalStateException::class.java) {
                q.receive(0,2,{ check(arrived.await(3,TimeUnit.SECONDS)); error("failed translation") },
                    follow={ { _,row,_ -> calls.incrementAndGet(); row } }) {
                    { _ -> arrived.countDown(); 1 }
                }
            }
            assertEquals("failed translation",failure.message)
            assertEquals(0,calls.get())
            assertEquals(0,q.pending)
        }
    }

    @Test fun seekingCancelsAnAnalysisInProgressWithoutReusingItsResult() {
        val running = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stale = CountDownLatch(1)
        GoScriptQueue<Int>().use { q ->
            assertEquals(0,q.receive(0,3,{ check(running.await(3,TimeUnit.SECONDS)); 0 },
                follow={ slot ->
                    if (slot == 1) null else { _,row,cancelled ->
                        running.countDown()
                        check(release.await(3,TimeUnit.SECONDS))
                        if (cancelled()) stale.countDown()
                        row
                    }
                }) { slot -> { _ -> slot } })
            q.reset()
            release.countDown()
            assertTrue(stale.await(3,TimeUnit.SECONDS))
            assertEquals(42,q.receive(2,1,{42}) { error("no more work") })
        }
    }

    @Test fun waitingReasonTracksTheEarliestUnfinishedStage() {
        val m = RunMetrics { 42L }
        val later = m.analysis.start(5,10,task="断句与语气")
        val current = m.translation.start(3,10)
        assertEquals("等待翻译",m.waitingForScript())
        m.translation.finish(current)
        val t = m.translation.start(6,10)
        val a = m.analysis.start(3,10,task="语气")
        assertEquals(2,m.analysis.count)
        assertEquals("等待语气",m.waitingForScript())
        m.analysis.finish(a)
        assertEquals("等待断句与语气",m.waitingForScript())
        m.analysis.finish(later)
        assertEquals("等待翻译",m.waitingForScript())
        m.translation.finish(t)
        assertEquals("等待中文脚本",m.waitingForScript())
    }

    @Test fun seekingReleasesOnlyTheProvisionalSlot() {
        val timeline = ScriptTimeline(120000,slot=FAST_SLOT)
        timeline.publish(0,lines)
        timeline.preview(1,lines)
        assertNotNull(timeline.view(FAST_SLOT))
        timeline.discardPreview()
        timeline.discardPreview()
        assertEquals(1,timeline.completedSlots)
        assertNull(timeline.view(FAST_SLOT))
        assertEquals(lines.size,timeline.view(0)!!.lines.size)
        timeline.preview(3,lines)
        assertNotNull(timeline.view(3*FAST_SLOT))
        timeline.publish(3,lines)
        assertEquals(2,timeline.completedSlots)
    }

    @Test fun repeatedClauseEndsUseOnlyTheLastMarkAndHintPerCue() {
        val cues = listOf(Cue(100,500,"你会吗"),Cue(600,2000,"我还在想…"))
        val r = JSONObject("""{"sentences":[
            {"end":0,"punct":"。","tone":"neutral","speed":1,"pauseMs":80},
            {"end":0,"punct":"?","tone":"question","speed":1.05,"pauseMs":190},
            {"end":1,"punct":"……","tone":"gentle","speed":1,"pauseMs":220}]}""")
        val decoded = decodeSentences(cues,r,true,true)
        assertEquals(listOf("你会吗？","我还在想…"),decoded.lines.map { it.text })
        assertEquals(listOf("question","gentle"),decoded.toned!!.map { it.reading.tone })
        assertEquals(listOf(190,220),decoded.toned.map { it.reading.pause })
        assertEquals(cues.map { it.start to it.end },decoded.toned.map { it.start to it.end })
        assertTrue(decoded.missing().isEmpty())
    }

    @Test fun malformedIndexesRemainInvalidAndPunctuationCannotAddWords() {
        for (items in listOf("""{"end":1},{"end":0}""","""{"end":-1}""","""{"end":1.5}""",
            """{"end":2}""","""{"end":1,"punct":"新增文本"}""")) {
            val response = JSONObject("""{"sentences":[$items]}""")
            assertThrows(IllegalArgumentException::class.java) { decodeSentences(lines,response,true,true) }
        }
        for (mark in listOf("...","……","…")) {
            val res = decodeSentences(lines,JSONObject("""{"sentences":[{"end":1,"punct":"$mark"}]}"""),true,false)
            assertEquals("AI…",res.lines.last().text)
            assertEquals("诶艾…",res.lines.last().spoken)
        }
    }

    @Test fun aLocalStopRequestsOnlyItsMissingToneAndKeepsExistingHints() {
        val cues = listOf(Cue(0,200,"我试过。"),Cue(200,700,"你觉得呢？"),Cue(750,2100,"还行。"))
        val input = JSONObject(analysisInput(cues,emptyList(),emptyList(),false)).getJSONArray("cues")
        assertTrue((0 until input.length()).all { input.getJSONObject(it).getBoolean("mustEnd") })
        val result = JSONObject("""{"sentences":[
            {"end":1,"punct":"","tone":"question","speed":0.96,"pauseMs":180},
            {"end":2,"punct":"","tone":"gentle","speed":1,"pauseMs":90}]}""")
        val decoded = decodeSentences(cues,result,true,true)
        assertEquals(listOf(0),decoded.missing())
        assertNull(decoded.toned)
        assertEquals(listOf("neutral","question","gentle"),decoded.withAvailableTones().map { it.reading.tone })
        val supplement = JSONObject("""{"0":{"tone":"serious","speed":1,"pauseMs":50},
            "1":{"tone":"neutral","speed":1,"pauseMs":30}}""")
        val final = applyTones(decoded.lines,supplement,decoded.known)
        assertEquals(listOf("serious","question","gentle"),final.map { it.reading.tone })
        assertEquals(180,final[1].reading.pause)
    }

    @Test fun aMissingLastClauseHintCannotInheritTheFirstClauseTone() {
        val response = JSONObject("""{"sentences":[
            {"end":1,"tone":"excited","speed":1.15,"pauseMs":400},
            {"end":1,"punct":"？"}]}""")
        val decoded = decodeSentences(lines,response,false,true)
        assertEquals(listOf(1),decoded.missing())
        assertNull(decoded.toned)
        assertFalse(decoded.withAvailableTones().any { it.reading.tone == "excited" })
        assertTrue(decoded.lines.first().reading.join)
    }
}

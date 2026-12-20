package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SemanticTranslationTest {
    private val lines = listOf(
        Cue(50,890,"They succeed because."),
        Cue(1000,2000,"they share ideas."),
        Cue(2400,3770,"Right?"),
        Cue(3800,4700,"Right.")
    )
    private fun material(cuts: Set<Int> = emptySet()) =
        SemanticInput(lines.map { it.text },listOf(110L,400L,30L,0L),cuts)

    @Test fun connectorInMisrecognisedPunctuationIsReunitedWithoutEditingRawText() {
        val input = material()
        assertEquals("They succeed because they share ideas.",input.lines.first())
        assertEquals("They succeed because.",lines.first().text)
        assertEquals(3,input.input.getJSONArray("0").length())
        val output = input.decode("""{"0":[{"to":1,"text":"他们能成功，是因为大家互相交流，对吧？","end":true},
            {"to":2,"text":"没错。","end":true}]}""")
        assertEquals(2,output.size)
        assertEquals(4,output.coverage())
        val aligned = translatedLines(lines,output)
        assertEquals(listOf(50L,3800L),aligned.map { it.start })
        assertEquals(listOf(3770L,4700L),aligned.map { it.end })
        assertEquals(alignedOriginal(lines,output),originalForTimings(lines,aligned))
        assertTrue(contextualLines(lines,aligned.map { it.text }).last().contains("没错。"))
    }

    @Test fun oneSourceMayBecomeTwoVoicesWithoutOverlappingOrLosingTheEnd() {
        val source = listOf(Cue(1500,5400,"Are you ready? Yes."))
        val input = SemanticInput(source.map { it.text },emptyList(),emptySet())
        val rows = input.decode("""{"0":[{"to":0,"text":"准备好了吗？好了。","cast":[[1,90,"主持"],[2,96,"嘉宾"]]}]}""")
        val turns = translatedLines(source,rows).flatMap(::dialogueTurns)
        assertEquals(2,turns.size)
        assertEquals(1500,turns.first().start)
        assertEquals(5400,turns.last().end)
        assertEquals(turns[0].end,turns[1].start)
        assertNotNull(jointRoles(turns,rows.single().cast,2))
    }

    @Test fun dialoguePacketsCorrectionsAndLongSilencesConstrainGrouping() {
        val marks = SpeakerMarks(listOf(SpeakerMark(50,890,0),SpeakerMark(1000,2000,1)))
        val cuts = semanticCuts(lines) { marks.role(it.start,it.end) }
        assertEquals(setOf(1,2),cuts)
        assertEquals(4,material(cuts).lines.size)
        val moved = listOf(Cue(29800,30000,"because"),Cue(30001,30200,"now"),Cue(33000,34300,"yes"))
        assertEquals(setOf(2),semanticCuts(moved))
        assertEquals(setOf(1,2),semanticCuts(moved,setOf(1)))
        val long = List(7) { i -> Cue(i*4000L,i*4000L+3850,"words") }
        assertEquals(setOf(3,6),semanticCuts(long))
    }

    @Test fun publicationCountsSourceCoverageAcrossRetriesAndCarriedTails() {
        val grouped = listOf(RenderedCue("前句","前句",sourceCount=2),RenderedCue("本句","本句",sourceCount=3))
        val bySlot = partitionTranslation(grouped,listOf(2,3,0))
        assertEquals(listOf(1,1,0),bySlot.map { it.size })
        assertThrows(IllegalArgumentException::class.java) { partitionTranslation(grouped,listOf(1,4)) }
        val full = requestBatch<RenderedCue>(5,{false},{fail()},2,{it.coverage()}) { _,_ -> grouped }
        assertEquals(2,full.rows.size)
        assertFalse(full.retried)
        val retry = requestBatch<RenderedCue>(5,{false},{},2,{it.coverage()}) { _,_ -> grouped.take(1) }
        assertTrue(retry.retried)
        assertEquals(2,retry.rows.coverage())
    }

    @Test fun incompleteOutOfOrderCrossSpeakerAndDuplicateRangesCannotPublish() {
        val input = material(setOf(2))
        val valid = """{"0":[{"to":0,"text":"前面。"}],"1":[{"to":2,"text":"后面。"}]}"""
        assertEquals(4,input.decode(valid).coverage())
        listOf(valid.replace("\"to\":2","\"to\":1"),valid.replace("\"to\":2","\"to\":3"),
            valid.replace("\"to\":0","\"to\":1"),valid.replace("\"to\":2","\"from\":0,\"to\":2"),
            valid.replace("\"to\":2","\"to\":1.9"),valid.replace("前面。","..."),"{}").forEach { json ->
            assertTrue(runCatching { input.decode(json) }.isFailure)
        }
        assertEquals(setOf(1),TranslationBatch(lines,emptyList(),emptyList(),setOf(1,2)).boundaries(1,4))
    }

    @Test fun optionalJointAnalysisAndSpeakerFieldsSurviveRegrouping() {
        val opt = DubbingOptions(service=TextService.GO,model="one",split=AnalysisMode.GO,tone=AnalysisMode.GO)
        val prompt = opt.semanticPrompt(CastConfig(max=2))
        assertFalse(prompt.contains("每个编号对应一条译文"))
        val input = SemanticInput(listOf("Do you","use it?"),emptyList(),emptySet())
        val rows = input.decode(prompt.substringAfter("示例 "))
        assertEquals(2,rows.single().sourceCount)
        assertEquals(1,rows.single().cast.size)
        assertEquals("question",rows.single().prosody?.getString("tone"))
        assertTrue(rows.single().spoken.contains("恰特吉皮提"))
        val separate = opt.copy(toneModel="different",splitModel="separate").semanticPrompt(null)
        assertFalse(separate.contains("pauseMs"))
        assertFalse(separate.contains("cast"))
    }

    @Test fun indexedFeedbackFindsOlderOverlapsAndJoinsOnlyMatchingRoles() {
        val marks = SpeakerMarks(listOf(
            SpeakerMark(1500,1900,1),SpeakerMark(0,3000,0),SpeakerMark(100,600,0),
            SpeakerMark(3000,3400,0),SpeakerMark(3400,4000,1)))
        assertEquals(0,marks.role(2000,3300))
        assertNull(marks.role(1300,2300))
        assertEquals(0,marks.role(800,1300))
        assertNull(marks.role(3399,3900))
        assertEquals(1,marks.role(3400,4000))
        assertNull(marks.role(4000,4500))
    }

    @Test fun oldManualMarksSurviveRewordingButNeverSpreadThroughASecondRole() {
        val marks = SpeakerMarks(listOf(SpeakerMark(500,3000,0),SpeakerMark(3000,4200,1)))
        assertEquals(0,marks.role(500,3000))
        assertEquals(0,marks.role(600,1550))
        assertEquals(1,marks.role(3000,4200))
        assertNull(marks.role(2500,3200))
        assertNull(marks.role(0,700))
        assertNull(marks.role(4200,5200))
    }
}

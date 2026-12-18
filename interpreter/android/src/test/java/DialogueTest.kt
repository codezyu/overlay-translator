package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class DialogueTest {
    @Test fun rapidInterviewKeepsSpeechAndTiming() {
        val text = "你读很多书吗？我读很多书。你读很多科幻小说吗？我读很多科学类书籍。你青少年时读什么？科技界很多人……你知道，我读 Isaac Asmov"
        val cue = Cue(79462,90556,text,Reading(pause=150),text.replace("Isaac Asmov","艾萨克阿西莫夫"))
        val turns = dialogueTurns(cue)
        assertEquals(6,turns.size)
        assertEquals(cue.start,turns.first().start)
        assertEquals(cue.end,turns.last().end)
        assertTrue(turns.zipWithNext().all { (a,b) -> a.end == b.start && !a.reading.join && a.reading.pause == 0 })
        assertEquals(cue.reading,turns.last().reading)
        assertEquals(text,turns.joinToString("") { it.text })
        assertEquals(cue.spoken,turns.joinToString("") { it.spoken })
    }

    @Test fun batchCastKeepsQuestionAndAnswerSeparate() {
        val raw = """{"0":{"text":"你读书吗？我常读。","end":true,"cast":[[1,97,"采访者"],[2,95,"受访者"]]}}"""
        val result = parseRendered(listOf("Do you read? I do."),raw,false).single()
        val turns = dialogueTurns(Cue(0,3000,result.text))
        val json = requireNotNull(jointRoles(turns,result.cast,2))
        val hints = readHints(json,turns,2)
        val swapped = alignIdentities(hints,mapOf(0 to "受访者",1 to "采访者"))
        assertEquals(listOf(1,0),turns.map { swapped.getValue(it.timeKey()).id })
        assertEquals("采访者",swapped.getValue(turns.first().timeKey()).name)
        val ids = resolveCast(CastConfig(CastMode.BOTH,2,2),intArrayOf(0,0),turns.map { hints[it.timeKey()] })
        assertArrayEquals(intArrayOf(0,1),ids)
        assertNull(jointRoles(turns,result.cast.take(1),2))
        assertNull(jointRoles(turns,result.cast,1))
    }

    @Test fun immediateIdentitiesRespectManualNamesAndDeduplicateReplays() {
        val history = IdentityHistory()
        repeat(3) { history.observe(0,CueTime(1,2),"采访者","你爱读书吗？") }
        assertEquals("采访者",history.profile(0,null).getString("identity"))
        assertEquals(1,org.json.JSONObject(history.toString()).getJSONObject("0").length())
        assertArrayEquals(intArrayOf(1,1),playbackRoles(CastConfig(CastMode.BOTH,2,2),
            intArrayOf(-1,-1),listOf(CastHint(1,40,"采访者"),null)))
        history.observe(0,CueTime(3,4),"采访者","你常读什么？")
        val reopened = IdentityHistory(org.json.JSONObject(history.toString()))
        assertEquals("采访者",reopened.profile(0,null).getString("identity"))
        assertEquals(2,reopened.profile(0,null).getJSONArray("examples").length())
        assertEquals("小张",reopened.profile(0,"小张").getString("identity"))
        assertEquals("",reopened.profile(1,null).getString("identity"))
    }

    @Test fun interviewRequestWithoutQuestionMark() {
        val text = "再给我举一个例子。健康之外积极愿景的例子。我会举其他例子。但让我先多强调一下健康，因为我觉得这是一个"
        val turns = dialogueTurns(Cue(1572070,1584316,text))
        assertEquals(4,turns.size)
        assertEquals("我会举其他例子。",turns[2].text)
        assertEquals(text,turns.joinToString("") { it.text })
        assertFalse(text in profileExamples(listOf(text)))
    }

    @Test fun correctSpeakerWithoutAskingForTwoPeople() {
        assertEquals(listOf(1),correctionChoices(0,listOf(0),CastConfig(CastMode.BOTH,2,2)))
        assertEquals(listOf(0),correctionChoices(1,listOf(0,1),CastConfig()))
        assertEquals(listOf(0,2),correctionChoices(1,listOf(2,0,1),CastConfig()))
    }

    @Test fun profileNumbersAreScopedToKnownPeople() {
        val json = org.json.JSONObject("""{"1":"提问的记者","2":"接受采访的研究者","3":"额外角色"}""")
        assertEquals(mapOf(0 to "提问的记者",1 to "接受采访的研究者"),parseIdentities(json,setOf(0,1)))
    }

    @Test fun conciseProfile() {
        assertEquals("主持人，用户纠正的发言「你爱读书吗？」",shortProfile("主持人","你爱读书吗？",true))
        assertEquals("受访者",shortProfile("受访者",null,false))
    }

    @Test fun keepSameSpeakerSentencesTogetherButSeparateAnswers() {
        val lines = dialogueTurns(Cue(0,6000,"我出生在这里。我在这里长大。你呢？我也是。"))
        val timeline = ScriptTimeline(6000)
        timeline.publish(0,lines)
        val track = timeline.view(0)!!
        assertEquals(2,track.sentenceEnd(0,intArrayOf(0,0,0,1)))
        assertEquals(1,track.sentenceEnd(0,intArrayOf(0,0,1,0)))
        assertEquals(0,track.sentenceEnd(0,intArrayOf(0,1,0,1)))
        assertEquals(3,track.sentenceEnd(0,intArrayOf(0,0,0,0)))
    }

    @Test fun leavesPlainOrUnalignedSpeechIntact() {
        for (cue in listOf(Cue(0,5000,"这是一句话。"),Cue(0,5000,"你呢？我也是。",spoken="我也是。"),Cue(0,300,"谁？我。"))) {
            assertEquals(listOf(cue),dialogueTurns(cue))
        }
    }
}

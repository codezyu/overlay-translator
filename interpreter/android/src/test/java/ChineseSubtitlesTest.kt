package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class ChineseSubtitlesTest {
    @Test fun embeddedExchangeHasIndependentSpeakerIntervalsBeforeAnyGoReply() {
        val text = "首期？对，首期。你是第一个。我是第一个。你是第一个"
        val turns = chineseTurns(Track("中文",longArrayOf(13520,17600),listOf(text)))
        assertEquals(5,turns.size)
        assertEquals(text,turns.joinToString("") { it.text })
        assertEquals(13520L,turns.first().start)
        assertEquals(17600L,turns.last().end)
        assertTrue(turns.zipWithNext().all { (a,b) -> a.end == b.start && b.start < b.end })
        val track = ChineseScript(turns).view()
        val speakers = intArrayOf(1,0,0,1,0)
        assertEquals(0,track.sentenceEnd(0,speakers))
        assertEquals(2,track.sentenceEnd(1,speakers))
        assertEquals(3,track.sentenceEnd(3,speakers))
    }

    @Test fun localChineseRemainsPlayableAndCloudRefinementDoesNotDuplicateIt() {
        val first = Cue(0,1200,"你好吗？")
        val last = Cue(64000,65000,"很好。")
        val t = ScriptTimeline(120000,ChineseScript(listOf(first,last)))
        assertTrue(t.ready(0))
        assertTrue(t.ready(64500))
        assertFalse(t.complete)
        val initial = t.view(0)!!
        assertEquals(listOf(first.text,last.text),initial.lines)
        t.publish(1,listOf(last.copy(reading=Reading(tone="gentle"))))
        val updated = t.view(0)!!
        assertEquals(initial.lines,updated.lines)
        assertArrayEquals(initial.bounds,updated.bounds)
        assertEquals("gentle",updated.readings.last().tone)
        t.publish(0,listOf(first))
        assertTrue(t.complete)
    }

    @Test fun interviewFallbackRespectsEvidenceAndSingleSpeakerMode() {
        val t = listOf("欢迎收听首期播客。","首期？","对，首期。","你是第一个。","我是第一个。","你是第一个。")
            .mapIndexed { i,s -> Cue(i*1000L,i*1000L+1000,s) }.asChineseTrack()
        val cfg = CastConfig(CastMode.BOTH)
        val local = IntArray(6) { -1 }
        val hints = MutableList<CastHint?>(6) { null }
        val ids = IntArray(6)
        t.fillInterviewTurns("",cfg.copy(max=1),local,hints,ids)
        t.fillInterviewTurns("",cfg.copy(mode=CastMode.LOCAL),local,hints,ids)
        t.copy(embeddedChinese=false).fillInterviewTurns("",cfg,local,hints,ids)
        assertArrayEquals(IntArray(6),ids)
        t.fillInterviewTurns("",cfg,local,hints,ids)
        assertArrayEquals(intArrayOf(0,1,0,0,1,0),ids)
        hints[1] = CastHint(0,99,"")
        local[2] = 0
        ids.fill(0)
        t.fillInterviewTurns("",cfg,local,hints,ids)
        assertArrayEquals(intArrayOf(0,0,0,0,1,0),ids)
    }
}

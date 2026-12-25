package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VideoPartsTest {
    private val video = bookSource("BV1qW4y1a7fU",JSONObject("""{"title":"课程","pages":[
        {"cid":700,"duration":10,"part":"上"},{"cid":30,"duration":6,"part":"下"}]}"""))
    private val first = video.parts.first().clip
    private val last = video.parts.last().clip
    private fun content(s: String) = VideoTranscript(listOf(Cue(1200,2200,s)),"字幕",5000,5000,true,listOf(0L..4999L))

    @Test fun consumesEndOnceAfterNarrationAndNeverOnPause() {
        val end = PartEnd()
        assertFalse(end.consume(false,false))
        end.playing()
        assertFalse(end.consume(false,true))
        assertTrue(end.consume(false,false))
        assertFalse(end.consume(false,false))
        end.playing()
        assertFalse(end.consume(true,false))
        assertFalse(end.consume(false,false))
        assertEquals("bvid=BV1qW4y1a7fU&cid=30&p=2",last.playerParams)
    }

    @Test fun selectedFifthPageRejectsSecondAndContinuesToSixth() {
        val id = "BV1mD421V76j"
        val second = Clip(id,1482872201L,"P2 · 经济学简介",730000)
        val fifth = Clip(id,1482872236L,"P5 · 宏观经济",824000)
        val sixth = Clip(id,1482872259L,"P6 · 生产力与增长",512000)
        val list = BookSource("经济学",listOf(second,fifth,sixth).map { BookPart(it,it.title) })
        assertTrue(fifth.wrongPart(second.cid,824000,list.parts))
        assertTrue(fifth.wrongPart(fifth.cid,730400,list.parts))
        assertFalse(fifth.wrongPart(0L,824300,list.parts))
        assertTrue(fifth.pageUrl.contains("bvid=$id&p=5&"))
        assertEquals(sixth,list.nextAfter(fifth))
    }

    @Test fun boundedAutoplayAndStalledNarration() {
        val start = AutoStart()
        assertTrue(start.request(0))
        assertFalse(start.request(800))
        assertTrue(start.request(1200))
        assertTrue(start.request(2400))
        assertFalse(start.request(3600))
        assertTrue(start.exhausted(3600))
        val end = PartEnd()
        end.playing()
        assertFalse(end.consume(false,true,50))
        assertTrue(end.consume(false,true,15050))
        assertFalse(end.consume(false,false,15051))
    }

    @Test fun preloadOnlyNearEndWithKnownDuration() {
        assertFalse(shouldPrepareNext(1000,0))
        assertFalse(shouldPrepareNext(999,6000))
        assertFalse(shouldPrepareNext(29999,60000))
        assertTrue(shouldPrepareNext(30000,60000))
        assertFalse(shouldPrepareNext(60000,60000))
        assertTrue(last.playerUrl.endsWith("cid=30&p=2&autoplay=0&danmaku=0"))
    }

    @Test fun followsPageOrderWithoutWrap() {
        assertEquals(last,video.nextAfter(first))
        assertNull(video.nextAfter(last))
        assertNull(video.nextAfter(first.copy(id="other")))
        assertNull(video.nextAfter(video.combined()))
        assertTrue(favoriteLink(last,"").endsWith("?p=2"))
        assertEquals(3,setOf(first,last,video.combined()).map { it.questionKey }.distinct().size)
    }

    @Test fun independentClocksSurviveHistory() {
        val buffer = PartTranscript(video)
        buffer.append(content("上篇"))
        val partial = buffer.snapshot()
        buffer.append(content("下篇"))
        assertFalse(partial.complete)
        assertEquals(1,partial.rows.size)
        val all = buffer.snapshot()
        assertTrue(all.complete)
        assertEquals(16000L,all.duration)
        val prompt = combinedSummary("课程",all,"总结",emptyList(),QuestionContext(8192),false) { _,_ -> error("fits") }
        val body = prompt.payload("test","high").toString()
        assertTrue(body.contains("P1 · 00:01") && body.contains("P2 · 00:01"))
        val turn = QuestionTurn("总结",prompt.decode("""{"answer":"测试","sources":[1,2]}"""))
        val saved = QuestionCodec.decode(JSONObject(QuestionCodec.encode(turn)))
        assertEquals(turn,saved)
        val quotes = saved.answer.quotes
        assertNotEquals(quotes.first().start,quotes.last().start)
        assertEquals(1200L,quotes.last().local().start)
        assertEquals(30L,quotes.last().part?.cid)
    }

    @Test fun longSummariesIncludeLastPartWithoutFalseTimeLinks() {
        val buffer = PartTranscript(video)
        buffer.append(content("上".repeat(9000)))
        buffer.append(content("下篇"))
        val prompt = combinedSummary("课程",buffer.snapshot(),"总结",emptyList(),QuestionContext(8192),false) { body,_ ->
            assertTrue(body.startsWith("P1") && body.endsWith("下篇"))
            "P1 上篇 P2 下篇"
        }
        val answer = prompt.decode("""{"answer":"摘要","sources":[1]}""")
        assertTrue(answer.quotes.isEmpty())
        assertTrue(answer.scope.contains("分段归纳"))
    }
}

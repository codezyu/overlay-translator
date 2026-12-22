package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CollectionTest {
    private val data = JSONObject("""{"ugc_season":{"id":5036577,"title":"研报合集","ep_count":2,
      "sections":[{"episodes":[{"title":"首集","bvid":"BV13xSFzFEH2","page":{"cid":42,"duration":3}}]},
      {"episodes":[{"title":"后续","bvid":"BV1utSFzZEr2","pages":[
       {"cid":43,"part":"甲","duration":5,"page":1},{"cid":44,"part":"乙","duration":8,"page":2}]}]}]}}""")
    private val video = videoCollection(data)!!
    @Test fun collectionNestedPagesAndStop() {
        assertEquals(CollectionLink(12433520,5036577),collectionLink("https://space.bilibili.com/12433520/lists/5036577?type=season"))
        assertEquals(CollectionLink(12433520,5036577),collectionLink("https://space.bilibili.com/12433520/channel/collectiondetail?sid=5036577"))
        assertNull(collectionLink("https://space.bilibili.com/12433520/lists/5036577?type=series"))
        val a = video.parts.first().clip
        val b = video.nextAfter(a)!!
        val c = video.nextAfter(b)!!
        assertEquals("bvid=BV1utSFzZEr2&cid=44&page=2",c.playerParams)
        assertNull(video.nextAfter(c))
        val member = video.forMember(b.id)!!
        assertEquals(2,member.parts.size)
        assertTrue(video.complete)
        assertSame(video,member.scopeFor(video.combined()))
        assertNotEquals(member.combined().questionKey,video.combined().questionKey)
        assertEquals("season-5036577",video.combined().questionKey)
        data.getJSONObject("ugc_season").put("ep_count",3)
        assertFalse(videoCollection(data)!!.complete)
    }
    @Test fun capturesVideoAndLocalPageInStoredQuotes() {
        val merged = PartTranscript(video)
        for (p in video.parts) merged.append(VideoTranscript(listOf(Cue(1000,2000,p.name)),"字幕",2000,2000,true,emptyList()))
        val material = merged.snapshot()
        val prompt = QuestionPrompt.make("研报",material,"哪一集",emptyList())
        val turn = QuestionTurn("哪一集",prompt.decode("""{"answer":"后续","sources":[3]}"""))
        val quote = QuestionCodec.decode(JSONObject(QuestionCodec.encode(turn))).answer.quotes.single()
        assertEquals("第3集 · 00:01",quote.label)
        assertEquals("BV1utSFzZEr2",quote.part!!.bvid)
        assertEquals(2,quote.part!!.page)
        assertEquals(44L,quote.part!!.cid)
        assertEquals(1000L,quote.local().start)
    }
}

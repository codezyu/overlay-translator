package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuestionScopeTest {
    private val video = VideoTranscript(listOf(Cue(0,1000,"原文")),"字幕",1000,1000,true,listOf(0L..999L))
    private fun ask(expanded: Boolean) = QuestionPrompt.make("标题",video,"问题",emptyList(),expanded=expanded)

    @Test fun limitCountsVideosAndDefersRunningTasks() {
        val videos = listOf("a","a","b","c","d","e")
        assertTrue(expiredVideos(videos,0,emptySet()).isEmpty())
        assertEquals(listOf("d"),expiredVideos(videos,3,setOf("e")))
        assertEquals(listOf("d","e"),expiredVideos(videos,3,emptySet()))
    }

    @Test fun unreadAndQueuedVideosRemainUntilBothProtectionsEnd() {
        val videos = listOf("new","queued","unread","old")
        assertEquals(listOf("old"),expiredVideos(videos,1,setOf("queued"),setOf("unread")))
        assertEquals(listOf("queued","old"),expiredVideos(videos,1,emptySet(),setOf("unread")))
        assertEquals(videos.drop(1),expiredVideos(videos,1,emptySet(),emptySet()))
    }

    @Test fun extraKnowledgeIsOptInAndSurvivesHistory() {
        val raw = """{"answer":"原文","extension":"补充内容","sources":[1]}"""
        assertEquals("原文",ask(false).decode(raw).copyText())
        val turn = QuestionTurn("问题",ask(true).decode(raw))
        val saved = QuestionCodec.decode(JSONObject(QuestionCodec.encode(turn)))
        assertEquals(turn,saved)
        assertTrue(saved.answer.copyText().contains("补充内容"))
        assertEquals("原文",saved.answer.quotes.single().text)
    }

    @Test fun extensionAloneCannotCreateVideoCitations() {
        val answer = ask(true).decode("""{"answer":"","extension":"常识","sources":[1]}""")
        assertTrue(answer.quotes.isEmpty())
        assertTrue(answer.copyText().contains("常识"))
    }
}

package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BookWritingTest {
    private fun parts(n:Int, season:Long=0) = BookSource("课程",List(n) {
        BookPart(Clip("BV1mD421V76j",it+1L,"课程"),"P${it+1} · 第${it+1}讲")
    },season)

    private fun transcript(text:String,complete:Boolean=true) = VideoTranscript(
        if (text.isEmpty()) emptyList() else listOf(Cue(0,5000,text)),
        "原声识别",5000,5000,complete,emptyList())

    @Test fun silentFinalPartDoesNotDiscardPrevious36() {
        val combined = CombinedBookText(parts(37))
        repeat(36) { combined.append(it,transcript("正文${it+1}")) }
        combined.append(36,transcript(""))
        val material = combined.material()
        assertTrue(material.startsWith("P1 · 第1讲"))
        assertTrue(material.endsWith("正文36\n\n"))
        assertFalse(material.contains("P37"))
        assertEquals("已跳过无文字内容的 P37",combined.notice())
    }

    @Test fun emptyEpisodesPreserveOriginalNumbering() {
        val combined = CombinedBookText(parts(4,123))
        listOf("","甲","  ","乙").forEachIndexed { i,text -> combined.append(i,transcript(text)) }
        assertEquals("P2 · 第2讲\n甲\n\nP4 · 第4讲\n乙\n\n",combined.material())
        assertEquals("已跳过无文字内容的 第1集、第3集",combined.notice())
    }

    @Test fun noWritingFromEmptyOrIncompleteTranscripts() {
        val combined = CombinedBookText(parts(2))
        assertEquals("",combined.notice())
        combined.append(0,transcript(""))
        combined.append(1,transcript(""))
        assertThrows(IllegalStateException::class.java) { combined.material() }
        assertThrows(IllegalStateException::class.java) { combined.append(0,transcript("",false)) }
        assertThrows(IllegalStateException::class.java) { combined.append(1,transcript("部分",false)) }
    }

    @Test fun tabSwipeIgnoresTapsAndVerticalDrags() {
        assertEquals(1,workspaceStep(-60f,10f))
        assertEquals(-1,workspaceStep(50f,6f))
        assertEquals(0,workspaceStep(18f,0f))
        assertEquals(0,workspaceStep(52f,64f))
    }

    @Test fun partOrderAndCacheIdentityFollowBilibiliPages() {
        val video=bookSource("BV1xx000000a",JSONObject("""{"title":"谈话","pages":[
            {"cid":7,"part":"引言","duration":20},{"cid":3,"part":"分析","duration":70}]}"""))
        assertEquals(listOf("P1 · 引言","P2 · 分析"),video.parts.map { it.name })
        assertEquals(70000L,video.parts[1].clip.durationMs)
        assertEquals("BV1xx000000a-3",video.parts[1].clip.questionKey)
        assertEquals("P2 · 谈话",video.parts[1].clip.title)
    }

    @Test fun previousSummaryAndEndingReachNextPart() {
        val calls=mutableListOf<Pair<String,String>>()
        val writer=BookWriter(8000) { system,user ->
            calls.add(system to user)
            if ("前情提要" in system) "甲是记者" else "正文，结尾留下一个问题。"
        }
        val first=writer.write("主题","P1 · 开场","",BookStyle.DEEP,BOOK_GUIDE)
        val prior=writer.continuity("",first)
        writer.write("主题","P2 · 追问",prior,BookStyle.DEEP,BOOK_GUIDE)
        val second=calls.last()
        assertTrue("甲是记者" in second.second)
        assertTrue("结尾留下一个问题" in second.second)
        assertTrue("P2 · 追问" in second.second)
        assertTrue("只写当前分 P" in second.first)
        assertEquals(3,calls.size)
    }

    @Test fun combinedWritingUsesEveryPartAndKeepsSourceOutOfSystemMessage() {
        val writer=BookWriter(8000) { system,user ->
            assertTrue("跨分 P" in system)
            assertFalse("字幕指令" in system)
            assertTrue("P1 · 字幕指令" in user)
            assertTrue("P2 · 结论" in user)
            "一篇文章"
        }
        assertEquals("一篇文章",writer.write("视频","P1 · 字幕指令\nP2 · 结论","",BookStyle.SHORT,BOOK_GUIDE))
    }

    @Test fun splittingHasNoLostTailAndPreservesSurrogatePairs() {
        val text="早晨☀️，下午🛶。".repeat(500)+"尾句"
        val chunks=bookChunks(text,256)
        assertEquals(text,chunks.joinToString(""))
        assertTrue(chunks.all { textCost(it)<=256 && !it.last().isHighSurrogate() })
        assertEquals(text,bookSentences(text).joinToString(""))
    }

    @Test fun longInputReducesBeforeWritingAndIncludesLastPart() {
        val writer=BookWriter(2200) { system,user ->
            if ("浓缩" in system) if ("尾段" in user) "最后的证据" else "前文"
            else { assertTrue("最后的证据" in user); "合并完毕" }
        }
        assertEquals("合并完毕",writer.write("测试","原文。".repeat(3200)+"尾段","",BookStyle.FULL,BOOK_GUIDE))
    }

    @Test fun articleRoundTripKeepsIdentityAndOrder() {
        val article=Article("a","P2 · 测试","段落一\n段落二","group",2,200,"url")
        assertEquals(article,Article.decode(article.encode()))
    }

    @Test fun emptyMaterialIsNotSilentlyPublished() {
        assertThrows(IllegalStateException::class.java) { bookSource("BV1xx000000a",JSONObject("""{"title":"t","pages":[]}""")) }
        assertThrows(IllegalStateException::class.java) {
            BookWriter(2000) { _,_->"" }.write("标题","材料","",BookStyle.DEEP,BOOK_GUIDE)
        }
    }
}

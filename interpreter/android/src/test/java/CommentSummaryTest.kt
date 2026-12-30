package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CommentSummaryTest {
    private fun row(id:Int, text:String, replies:Int=0, parent:Int=0) = JSONObject()
        .put("rpid",id).put("rcount",replies).put("parent",parent)
        .put("content",JSONObject().put("message",text))
    private fun view(count:Int) = JSONObject().put("aid",10).put("title","视频")
        .put("stat",JSONObject().put("reply",count))
    private fun page(next:Int, vararg replies:JSONObject) = JSONObject()
        .put("cursor",JSONObject().put("is_end",next==0).put("next",next))
        .put("replies",JSONArray(replies.toList()))

    @Test fun includesPinnedAndAllNestedPagesWithoutDuplicatePreviews() {
        val pin = row(1,"置顶",3).put("replies",JSONArray().put(row(2,"同文",parent=1)))
        val thread = readComments("BV") { path ->
            when {
                path.startsWith("/x/web") -> view(5)
                path.endsWith("next=0") -> page(19,pin).put("top_replies",JSONArray().put(pin))
                path.endsWith("next=19") -> page(0,row(5,"末页"))
                "pn=1" in path -> JSONObject("""{"page":{"size":2,"count":3}}""")
                    .put("replies",JSONArray().put(row(2,"同文",parent=1)).put(row(3,"同文",parent=1)))
                "pn=2" in path -> JSONObject("""{"page":{"size":2,"count":3}}""")
                    .put("replies",JSONArray().put(row(4,"回复",parent=3)))
                else -> error(path)
            }
        }
        assertTrue(thread.complete)
        assertEquals(listOf(1L,2L,3L,4L,5L),thread.rows.map { it.id })
        assertTrue(thread.rows.first().pinned)
        assertEquals(3L,thread.rows[3].parent)
    }

    @Test fun refusesIncompleteCountsAndRepeatedCursors() {
        val missing=readComments("BV") { if ("view" in it) view(2) else page(0,row(1,"唯一")) }
        assertFalse(missing.complete)
        val looping=readComments("BV") { if ("view" in it) view(1) else page(9,row(1,"重复返回")) }
        assertFalse(looping.complete)
        val child=readComments("BV") {
            when {
                "view" in it -> view(1)
                "main" in it -> page(0,row(1,"回复未返回",1))
                else -> JSONObject("""{"page":{"size":20,"count":0},"replies":[]}""")
            }
        }
        assertFalse(child.complete)
    }

    private fun summary(count:Int) = CommentSummary(List(count) {
        VideoComment(it+1L,0,0,"匿名","第${it+1}条",0,0,emptyList(),"BV",false)
    })

    @Test fun savedCommentTurnRetainsSourcesBeyondVideoQuoteLimits() {
        val rows=summary(113).rows.toMutableList()
        rows[0]=rows[0].copy(pinned=true,text="长评论".repeat(350))
        rows[112]=rows[112].copy(parent=2,root=1,pictures=listOf("https://example.org/1.jpg"))
        val report=CommentReport(rows,listOf(CommentPoint(0,"观点",(1..112).toList()),CommentPoint(2,"质疑",listOf(113))))
        val turn=QuestionTurn("评论总结",report.answer("113 条"))
        val restored=QuestionCodec.decode(JSONObject(QuestionCodec.encode(turn)))
        assertEquals(turn,restored)
        assertTrue(restored.answer.text.contains("#113"))
        assertEquals(2,restored.answer.comments!!.groups().size)
        assertTrue(restored.answer.quotes.isEmpty())
    }

    @Test fun incompleteCommentPagesNeverBecomeAnAnswer() {
        val options=QuestionOptions(null,"","",Recognition.OFF,null,QuestionContext(32000))
        val clip=Clip("BVtest",10,"课程")
        val e=assertThrows(IllegalStateException::class.java) {
            commentAnswer(clip,options,{false},{ _,path ->
                if ("view" in path) view(2) else page(0,row(1,"第一条"))
            },{})
        }
        assertTrue(e.message!!.contains("1 / 2"))
        assertThrows(TaskCancelled::class.java) {
            commentAnswer(clip,options,{true},{ _,_ -> error("取消后不应读取") },{})
        }
    }

    @Test fun batchesHaveNoSampleLimitOrTruncation() {
        val s=summary(101)
        val output=s.summarize(7168) { _,_,_,raw ->
            val rows=JSONArray(raw)
            val ids=List(rows.length()) {
                val item=rows.getJSONObject(it)
                val n=item.getInt("n")
                assertEquals(s.rows[n-1].text,item.getString("正文"))
                n
            }
            """{"items":[{"category":1,"summary":"观点","ids":$ids}]}"""
        }
        assertEquals((1..101).toList(),output.flatMap { it.numbers })
    }

    @Test fun missingDuplicateOrInventedIdsNeverPassAsComplete() {
        for (ids in listOf("[1]","[1,1,2]","[1,3]")) {
            assertThrows(IllegalStateException::class.java) {
                summary(2).summarize(7168) { _,_,_,_ ->
                    """{"items":[{"category":1,"summary":"观点","ids":$ids}]}"""
                }
            }
        }
    }
}

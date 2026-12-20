package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ShortSpeechTest {
    @Test fun aAndIAreAlwaysSpokenTogetherWithoutAlteringDisplay() {
        for (word in listOf("AI","A I","A　I","A. I","A  I")) {
            val display = "谈谈$word 模型"
            assertEquals("谈谈诶艾 模型",pronunciation(display,JSONObject().put(word,"诶 爱")))
            assertEquals("谈谈诶艾 模型",readEnglish(display) { "错误的旧读法" })
            assertEquals("谈谈诶艾 模型",mixedReading(display) { "错误的旧读法" })
            val t = Track("中文",longArrayOf(0,1000),listOf(display),speech=listOf("谈谈诶 爱 模型"))
            assertEquals("谈谈诶艾 模型",t.spoken(0))
            assertEquals(display,t.lines.single())
        }
        assertEquals("OpenAI 和 TRAIL",initialReading("OpenAI 和 TRAIL"))
        assertEquals("GPT",compactInitials("G P T"))
        assertEquals("I like it",compactInitials("I like it"))
    }

    @Test fun useTheFullProperNameBeforeReplacingAnAcronymInsideIt() {
        val read = JSONObject().put("Acme AI","艾克米诶艾").put("AI","错误")
        assertEquals("艾克米诶艾和诶艾",pronunciation("Acme A I和AI",read))
        assertEquals("用欧盆诶艾",readEnglish("用Open A I") { null })
        assertEquals("欧盆诶艾的诶艾",mixedReading("Open AI的AI") { null })
    }

    @Test fun termReadingsAreConsistentInsideOnlyTheirOwnVideo() {
        val one = SpokenTerms()
        fun row(word: String) = parseRenderedItem("I use ACME",
            JSONObject().put("text","我用ACME").put("read",JSONObject().put("ACME",word)),false)
        val a = one.apply(row("艾克米"))
        val b = one.apply(row("艾克梅"))
        assertEquals(a.spoken,b.spoken)
        assertEquals("我用艾克米",one.apply(RenderedCue("我用ACME","我用ACME")).spoken)
        assertEquals("我用艾克梅",SpokenTerms().apply(row("艾克梅")).spoken)
        val later = SentenceResult(listOf(Cue(0,500,b.text+"。",spoken="旧读法。")))
        assertEquals("我用艾克米。",later.withSpeech(listOf(b)).lines.single().spoken)
    }

    @Test fun interjectionsAttachOnlyToNearbyDialogueFromTheSameRole() {
        val t = Track("中文",longArrayOf(0,380,520,1950),listOf("啊。","我明白了。"),
            listOf(Reading(pause=120),Reading()))
        assertEquals(1,t.sentenceEnd(0,intArrayOf(1,1)))
        assertEquals("啊，我明白了。",t.spokenGroup(0,1,false))
        assertEquals(0,t.sentenceEnd(0,intArrayOf(1,2)))
        assertEquals(0,t.sentenceEnd(0,intArrayOf(-1,-1)))
        assertEquals(0,t.sentenceEnd(0,null))
        assertEquals(0,t.copy(bounds=longArrayOf(0,380,1800,2500)).sentenceEnd(0,intArrayOf(1,1)))
        assertEquals(0,t.copy(lines=listOf("不。","我明白了。")).sentenceEnd(0,intArrayOf(1,1)))
        assertEquals("嗯。",t.copy(lines=listOf("嗯","是吗？")).spokenGroup(0,0,false))
    }

    @Test fun normalOneWordAnswersAndLongExclamationsRemainIntact() {
        for (value in listOf("不","没","对","是","啊？","啊！","嗯，我知道。","A"))
            assertEquals(0,interjectionLimit(value,310))
        assertEquals(0,interjectionLimit("嗯。",2080))
        val rate = 16000
        val normal = ShortArray(8500) { 600 }
        val ms = interjectionLimit("啊。",420)
        assertSame(normal,limitInterjection(normal,rate,ms))
        val long = ShortArray(32000){ if (it in 10000..10700) 2 else 660 }
        assertSame(long,limitInterjection(long,rate,0))
        val fixed = limitInterjection(long,rate,ms)
        assertTrue(fixed.size in 10000..10700)
        assertEquals(0,fixed.last().toInt())
        assertEquals(660,fixed[1000].toInt())
    }
}

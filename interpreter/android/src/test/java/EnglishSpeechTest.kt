package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class EnglishSpeechTest {
    @Test fun mixedVoicesBypassOldTransliterations() {
        val t=Track("中文",longArrayOf(0,500,500,1000),listOf("研究OpenAI","GDP增长10%"),
            speech=listOf("研究欧盆诶艾","吉迪皮增长百分之十"))
        assertEquals("研究 OpenAI GDP 增长百分之十",t.spokenGroup(0,1,false,bilingual=true))
        assertEquals("研究OpenAI",t.lines.first())
        assertEquals("用派森学习经济学",readEnglish("用Python学习economics"){ null })
        assertEquals("经济学",readEnglish("economics"){ null })
        assertEquals("自定义",readEnglish("economics"){ "自定义" })
    }

    @Test fun englishPhonesStayAlignedWithTones() {
        val entries=mapOf("a." to "ey 9","i." to "ay 9","open" to "ow p ah n 9 7 8 7")
        val extra=MeloLexicon.additions(entries)
        assertEquals("诶艾 和 openai",MeloLexicon.text("A.I 和 Open AI"))
        assertEquals("ow p ah n ey ay 9 7 8 7 9 9",extra["openai"])
        assertNull(extra["gdp"])
    }

    @Test fun twoIndependentModelsStayWarmAndBigModelsAreNotDuplicated() {
        val lanes=LocalVoiceLanes()
        assertEquals(0,lanes.acquire("a",true,true))
        assertEquals(1,lanes.acquire("b",true,true))
        lanes.finish(0); lanes.finish(1)
        assertEquals(1,lanes.acquire("b",true,true))
        assertEquals(0,lanes.acquire("a",true,true))
        lanes.reset()
        lanes.finish(0); lanes.finish(1)
        assertEquals(0,lanes.acquire("a",true,true))
        assertEquals(1,lanes.acquire("a",true,true))
        lanes.finish(0); lanes.finish(1)
        lanes.reset()
        assertEquals(0,lanes.acquire("big",true,false))
        assertEquals(0,lanes.acquire("big",true,false))
    }
}

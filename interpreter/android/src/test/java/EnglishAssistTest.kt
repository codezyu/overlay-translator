package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class EnglishAssistTest {
    @Test fun languagesKeepOrderAndPhrases() {
        val parts=speechPieces("我用Python和ChatGPT研究Gross Domestic Product，GDP增长10%。")
        assertEquals(listOf("我用","Python","和","Chat G P T","研究","Gross Domestic Product","G D P","增长百分之十。"),parts.map { it.text })
        assertEquals(listOf(false,true,false,true,false,true,true,false),parts.map { it.english })
        assertEquals(95,parts[5].pauseMs)
        assertEquals("Open A I",speechPieces("OpenAI").single().text)
        assertEquals("Python 3.11",speechPieces("Python 3.11").single().text)
    }

    @Test fun nativeBilingualAndChineseOnly() {
        fun helper(id:String, text:String="Hello", available:List<VoicePack> = EnglishAssist.packs) =
            EnglishAssist.select(VoicePackCatalog.byId(id)!!,text) { it in available }
        assertNull(helper("melo-zh-en"))
        assertNull(helper("kokoro-v1_1"))
        assertNull(helper("matcha-zh-baker","只说中文。"))
        assertNull(helper("matcha-zh-baker",available=emptyList()))
        assertEquals(EnglishAssist.female,helper("matcha-zh-baker"))
        assertEquals(EnglishAssist.male,helper("vits-zh-ll"))
        assertEquals(EnglishAssist.female,helper("vits-zh-ll",available=listOf(EnglishAssist.female)))
    }

    @Test fun resamplesAndJoinsInOrder() {
        val parts=speechPieces("中文Hello中文")
        val output=joinSpeech(parts,22050) {
            if (it.english) VoicePcm(FloatArray(16000) { -0.2f },16000)
            else VoicePcm(FloatArray(22050) { 0.1f },22050)
        }
        assertEquals(22050*3+2*(22050*24/1000),output.size)
        assertEquals(0.1f,output[1000],0.001f)
        assertTrue(output[30000]<0)
        assertEquals(0.1f,output[50000],0.001f)
        assertEquals(0f,output.last(),0.001f)
    }
}

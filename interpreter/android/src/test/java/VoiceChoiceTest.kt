package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VoiceChoiceTest {
    @Test fun filterBySpeechLanguage() {
        for (language in listOf("zh","cmn","yue","zho","ZH")) assertTrue(isChineseVoice(language))
        for (language in listOf("ja","en","fr","")) assertFalse(isChineseVoice(language))
    }

    @Test fun switchingEnginesDropsOldVoiceName() {
        val old = VoiceChoice("one","voice1")
        assertEquals(old,old.inEngine("one"))
        assertEquals(VoiceChoice("two"),old.inEngine("two"))
        assertEquals(VoiceChoice(),old.inEngine(null))
    }

    @Test fun localPackEngineRoundTrips() {
        val engine = localEngine("matcha-zh-baker")
        assertEquals("local:matcha-zh-baker", engine)
        assertEquals("matcha-zh-baker", localPackId(engine))
        assertNull(localPackId("com.example.tts"))
        assertNull(localPackId(null))
    }

    @Test fun missingVoiceFallsBackWithinSelectedEngine() {
        val old = VoiceChoice("one","voice1")
        assertEquals(old,old.availableIn(listOf("voice1","voice2")))
        assertEquals(VoiceChoice("one"),old.availableIn(listOf("voice2")))
        assertEquals(VoiceChoice("one"),old.availableIn(emptyList()))
    }
}

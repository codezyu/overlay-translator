package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test


class DubbingPreferencesTest {
    private val settings = DubbingOptions(Recognition.CLOUD,TextService.GO,"deepseek",
        "https://example.org/chat","workspace",true,true,"test-audio","test-go",
        mapOf(TextService.GO to ServiceProfile("deepseek","test-go"),
            TextService.CUSTOM to ServiceProfile("another","test-custom")))

    @Test fun restoredProfilesStaySeparate() {
        val decoded = OptionsCodec.decode(OptionsCodec.encode(settings))
        assertEquals(settings,decoded)
        assertEquals("test-custom",decoded.profiles[TextService.CUSTOM]?.key)
        assertEquals("test-go",decoded.textKey)
        assertEquals("test-audio",decoded.audioKey)
    }

    @Test fun inactiveProfilesSurviveDisablingTranslation() {
        val off = settings.copy(service=TextService.OFF, model="", textKey="")
        val decoded = OptionsCodec.decode(OptionsCodec.encode(off))
        assertEquals(TextService.OFF,decoded.service)
        assertEquals("",decoded.textKey)
        assertEquals("test-go",decoded.profiles[TextService.GO]?.key)
    }
}

package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import javax.crypto.KeyGenerator

class DubbingPreferencesTest {
    private fun key() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val settings = DubbingOptions(Recognition.CLOUD,TextService.GO,"deepseek",
        "https://example.org/chat","workspace",true,true,"test-audio","test-go",
        mapOf(TextService.GO to ServiceProfile("deepseek","test-go"),
            TextService.CUSTOM to ServiceProfile("another","test-custom")))

    @Test fun restoredProfilesStaySeparateAndEncrypted() {
        val secret = key()
        val encoded = OptionsCodec.encode(settings,secret)
        assertNotEquals(encoded,OptionsCodec.encode(settings,secret))
        assertFalse(encoded.contains("test-go"))
        val decoded = OptionsCodec.decode(encoded,secret)
        assertEquals(settings,decoded)
        assertEquals("test-custom",decoded.profiles[TextService.CUSTOM]?.key)
        assertEquals("test-go",decoded.textKey)
        assertFalse(decoded.toString().contains("test-go"))
    }

    @Test fun rejectsTamperingAndWrongKey() {
        val secret = key()
        val encoded = OptionsCodec.encode(settings,secret)
        assertTrue(runCatching { OptionsCodec.decode(encoded,key()) }.isFailure)
        val changed = (if (encoded.first() == 'A') "B" else "A") + encoded.drop(1)
        assertTrue(runCatching { OptionsCodec.decode(changed,secret) }.isFailure)
    }
}

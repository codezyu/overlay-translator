package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VoicePlaybackStateTest {
    private val preferred=RoleVoice("personal-1",0)
    private val fallback=RoleVoice("melo-zh-en",0)

    @Test fun retriesOnlySubstitutionsOrChangedPlans() {
        val clip=PreparedSpeech(File("unused"),preferred,fallback)
        assertFalse(clip.invalidFor(preferred,false,false))
        assertTrue(clip.invalidFor(preferred,false,true))
        assertTrue(clip.invalidFor(fallback,false,false))
        assertFalse(clip.copy(rendered=preferred).invalidFor(preferred,false,true))
        assertTrue(clip.invalidFor(preferred,true,false))
    }
    @Test fun routesReportTheVoiceActuallyRendered() {
        val state=VoicePlaybackState()
        val v=PlayingVoice(1,0,preferred,fallback,fallback)
        state.publish(v)
        val calls=mutableListOf<String?>()
        val watch:(PlayingVoice?)->Unit={ playing -> calls.add(playing?.describe { it.packId }) }
        state.observe(watch)
        state.publish(v)
        state.publish(v.copy(requested=fallback))
        state.publish(null)
        state.remove(watch)
        state.publish(v)
        assertEquals(listOf("回退到默认 · melo-zh-en","默认音色 · melo-zh-en",null),calls)
    }
    @Test fun cachedSpellingAndLearnedPronunciationWorkWithBilingualEngines() {
        assertEquals("用苹果手机16拍摄",mixedReading("用iPhone16拍摄"){null})
        assertEquals("苹果手机和苹果手机",mixedReading("IPHONE和iphone"){null})
        assertEquals("用爱疯 Pro",mixedReading("用iPhone Pro"){if(it=="iphone") "爱疯" else null})
        assertEquals("未知 Acme",mixedReading("未知 Acme"){null})
    }
}

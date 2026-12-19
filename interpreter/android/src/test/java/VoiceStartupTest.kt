package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VoiceStartupTest {
    private val local = VoiceChoice(localEngine("melo-zh-en"),"0")

    @Test fun openingHomeDefersLocalEngineUntilTheFirstVideo() {
        val state = VoiceStartup()
        var loads = 0
        assertTrue(state.defer(local,false))
        assertEquals(0,loads)
        repeat(3) {
            state.videoRequested {
                loads++
                state.videoRequested { fail("reentrant load") }
            }
        }
        assertEquals(1,loads)
    }

    @Test fun shareIntentCloudAndSystemKeepTheirExistingStartup() {
        val state = VoiceStartup()
        assertFalse(state.defer(local,true))
        assertFalse(state.defer(VoiceChoice(),false))
        assertFalse(state.defer(VoiceChoice("cloud:example","1"),false))
        state.videoRequested { fail("started twice") }
    }

    @Test fun explicitChoiceOrDisableSupersedesDeferredDefaultAndOlderCallbacks() {
        val state = VoiceStartup()
        assertTrue(state.defer(local,false))
        val first = state.changeEngine()
        assertEquals(first,state.version)
        state.videoRequested { fail("restored unselected voice") }
        val second = state.changeEngine()
        assertNotEquals(first,second)
        assertEquals(second,state.version)
    }
}

package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sin

class VoiceMatchTest {
    private fun sound(hz: Int) = FloatArray(32000) { i -> (sin(i*2*Math.PI*hz/16000)*0.4).toFloat() }

    @Test fun avoidsShortSilentAndAmbiguousSamples() {
        assertNull(voiceRegister(FloatArray(32000),16000))
        assertNull(voiceRegister(sound(110).take(4000).toFloatArray(),16000))
        assertNull(voiceRegister(sound(170),16000))
        assertNull(voiceRegister(sound(115)+sound(230),16000))
        assertEquals(VoiceType.M,voiceRegister(sound(110),16000))
        assertEquals(VoiceType.F,voiceRegister(sound(215),16000))
    }

    @Test fun ambiguousMappingDoesNotLockAndLaterContradictionsCannotFlip() {
        val l = VoiceLocks()
        val samples = mapOf(2 to VoiceType.M,4 to VoiceType.F)
        l.observe(mapOf(0 to listOf(2,4)),samples)
        assertTrue(l.types.isEmpty())
        l.observe(mapOf(0 to listOf(2,2,4)),samples)
        l.assigned[0] = RoleVoice("vits-zh-ll",4)
        l.observe(mapOf(0 to listOf(4,4,4)),samples)
        assertEquals(VoiceType.M,l.types[0])
        assertEquals(4,l.assigned[0]?.sid)
    }

    @Test fun curatedIdsAndManualPriority() {
        val ll = VoicePackCatalog.byId("vits-zh-ll")!!
        assertEquals(5,ll.speakers)
        assertEquals(listOf(1,4),ll.voices.map { it.sid })
        assertFalse(RoleVoice(ll.id,0).validFor(ll))
        val preferred = RoleVoice(ll.id,4)
        val types = mapOf(0 to VoiceType.M,1 to VoiceType.M)
        val ids = listOf(0,1)
        val packs = listOf(ll,VoicePackCatalog.byId("melo-zh-en")!!)
        val automatic = castVoices(ids,packs,preferred,emptyMap(),CastConfig(),types)
        assertEquals(preferred,automatic[0])
        assertEquals(1,automatic[1]?.sid)
        val pinned = RoleVoice("melo-zh-en",0)
        assertEquals(pinned,castVoices(ids,packs,preferred,mapOf(0 to pinned),CastConfig(),types)[0])
        assertEquals(pinned,castVoices(ids,packs,preferred,emptyMap(),CastConfig(min=2,max=2,types="FM"),types)[0])
    }
}

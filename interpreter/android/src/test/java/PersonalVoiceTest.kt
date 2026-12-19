package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class PersonalVoiceTest {
    private val personal = PersonalVoice("personal-test","访谈",VoiceType.M,"视频","owner",true,5.0).pack()
    private val role = RoleVoice(personal.id,0)

    @Test fun rejectsBadReferences() {
        assertNull(cleanVoiceSample(FloatArray(16000) { 0.2f }))
        assertNull(cleanVoiceSample(FloatArray(48000)))
        assertNull(cleanVoiceSample(FloatArray(48000) { 1f }))
        assertNull(cleanVoiceSample(FloatArray(48000) { if (it%16000 == 0) 0.8f else 0f }))
    }

    @Test fun trimsAndBoundsInput() {
        val sample = cleanVoiceSample(FloatArray(240000) { if (it<32000) 0f else 0.2f })!!
        assertEquals(160000,sample.size)
        assertEquals(1600,sample.indexOfFirst { it != 0f })
    }

    @Test fun favoritesOnlyUsedWhenSelected() {
        val standard = VoicePackCatalog.packs.first()
        fun cast(default:RoleVoice?, manual:Map<Int,RoleVoice>) = mixedCastVoices(
            listOf(0,1),listOf(personal,standard),default,manual,CastConfig(),ServiceDirectory(emptyList()))
        assertFalse(role in cast(null,emptyMap()).values)
        assertEquals(role,cast(role,emptyMap())[0])
        assertEquals(role,cast(null,mapOf(1 to role))[1])
        assertFalse(role.copy(sid=1).validFor(personal))
        assertEquals(VoiceType.M,personal.voiceType())
    }
}

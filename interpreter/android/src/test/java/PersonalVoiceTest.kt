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

    @Test fun collisionUsesDistinctSupportedVoices() {
        val votes = mapOf(0 to listOf(7,7,7,7), 1 to listOf(7,7,7,8,8))
        assertEquals(mapOf(0 to 7,1 to 8),distinctSamples(votes))
        assertTrue(distinctSamples(mapOf(0 to listOf(4),1 to listOf(4))).isEmpty())
    }

    @Test fun combinesShortTurnsAndRejectsClipping() {
        val short = FloatArray(19000) { .1f }
        assertNull(referenceSample(listOf(short,FloatArray(20000){1f})))
        val ref = referenceSample(listOf(short,short,short))!!
        assertTrue(ref.size in 48000..96000)
        assertEquals(57000,ref.count { it == .1f })
    }

    @Test fun unfavoritePreservesIdentityAndSource() {
        val v = PersonalVoice("personal-a","访谈",VoiceType.M,"视频","role",true,6.0)
        val unstarred = v.copy(favorite=false)
        assertEquals("视频角色",unstarred.section)
        assertEquals("本地导入",unstarred.copy(owner="").section)
        assertEquals(v.pack().id,unstarred.pack().id)
        assertEquals("我的收藏",unstarred.copy(favorite=true).section)
    }
}

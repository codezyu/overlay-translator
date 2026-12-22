package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class InitialVoiceTest {
    private val male = PersonalVoice("personal-m","男",VoiceType.M,"","m",true,4.0)
    private val female = male.copy(id="personal-f",name="女",type=VoiceType.F,owner="f")
    private val m = RoleVoice(male.id,0)
    private val f = RoleVoice(female.id,0)
    private val locks = VoiceLocks()
    private fun resolve(manual: Map<Int,RoleVoice> = emptyMap(),samples: List<PersonalVoice> = listOf(male,female)) =
        VoiceResolver.resolve(listOf(0,1),samples.filter { it.favorite }.map { it.pack() },m,manual,
            CastConfig(),ServiceDirectory(emptyList()),locks,samples)
    @Test fun lateRegisterReleasesProvisionalDefault() {
        locks.assigned.putAll(resolve())
        locks.types[1] = VoiceType.M
        assertEquals(mapOf(0 to f,1 to m),resolve())
        locks.types[0] = VoiceType.F
        assertEquals(mapOf(0 to f,1 to m),resolve())
        assertEquals(m,resolve(mapOf(0 to m))[0])
        assertFalse(f in resolve(samples=listOf(male,female.copy(favorite=false))).values)
    }
    @Test fun pinLeavesSecondVoiceAvailable() {
        locks.assigned[1] = m
        assertEquals(mapOf(0 to m,1 to f),resolve(mapOf(0 to m)))
    }
    @Test fun genderAwareFallbackBeforeDefault() {
        val standard = RoleVoice("fanchen-wnj",0)
        val alternative = backupVoice(standard,emptySet(),VoiceType.F,VoicePackCatalog.packs,false)
        assertEquals(VoiceType.F,VoicePackCatalog.byId(alternative!!.packId)!!.voiceType())
    }
    @Test fun personalUsesOriginalAcronymEvenWhenOldPhoneticSpeechIsCached() {
        val line = Track("zh",longArrayOf(0,2000),listOf("A I 与 GPU 增长10%"),speech=listOf("诶艾与吉皮优增长百分之十"))
        assertEquals("AI 与 GPU 增长百分之十",line.spokenGroup(0,0,false,true))
        assertEquals("诶艾与吉皮优增长百分之十",line.spokenGroup(0,0,false))
        assertEquals("OpenAI 开发的 AI",personalReading("OpenAI 开发的 A.I"))
    }
}

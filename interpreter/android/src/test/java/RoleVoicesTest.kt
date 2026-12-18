package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class RoleVoicesTest {
    private val melo = RoleVoice("melo-zh-en",0)
    private val baker = RoleVoice("matcha-zh-baker",0)
    private val dual = RoleVoice("matcha-zh-en",0)
    private val multi = RoleVoice("kokoro-v1_1-int8",58)
    private fun packs(vararg voices: RoleVoice) = voices.map { VoicePackCatalog.byId(it.packId)!! }
    private val ids = listOf(0,1,2)

    @Test fun threeSingleVoiceModelsCanShareSidZero() {
        val plan = allocateRoles(ids,packs(melo,baker,dual),baker,emptyMap())
        assertEquals(baker,plan[0])
        assertEquals(setOf(melo,baker,dual),plan.values.toSet())
        assertEquals(3,plan.size)
    }

    @Test fun manualTargetsCanShareAPackAndSurviveDefaultChanges() {
        val chosen = mapOf(0 to melo,1 to multi,2 to multi.copy(sid=3))
        val all = packs(melo,baker,multi)
        for (preferred in listOf(null,multi,baker)) {
            assertEquals(chosen,allocateRoles(ids,all,preferred,chosen))
        }
        assertEquals(2,allocateRoles(ids,packs(melo),null,mapOf(0 to melo,1 to melo)).size)
    }

    @Test fun automaticRolesAvoidManualChoicesAndRespectExhaustion() {
        val manual = mapOf(2 to baker)
        val plan = allocateRoles(ids,packs(baker,dual),baker,manual)
        assertEquals(baker,plan[2])
        assertEquals(dual,plan[0])
        assertNull(plan[1])
        assertTrue(allocateRoles(ids,emptyList(),null,manual).isEmpty())
    }

    @Test fun missingAndInvalidTargetsDoNotLeakToOtherPacks() {
        val manual = mapOf(0 to multi,1 to baker.copy(sid=99))
        val plan = allocateRoles(ids,packs(baker,melo),null,manual)
        assertEquals(setOf(baker,melo),plan.values.toSet())
        assertEquals(multi,allocateRoles(ids,packs(baker,melo,multi),null,manual)[0])
    }

    @Test fun restoreUsesSpeechTimesNotTransientIds() {
        val original = listOf(Turn(0,1000,0),Turn(1200,2500,1))
        val memory = RoleMemory()
        memory.choose(0,melo,original)
        memory.choose(1,multi,original)
        val loaded = RoleMemory.decode(memory.encode())
        loaded.restore(listOf(Turn(3000,4000,0)))
        assertTrue(loaded.manual().isEmpty())
        loaded.restore(listOf(Turn(1230,2450,0),Turn(15,970,1)))
        assertEquals(mapOf(0 to multi,1 to melo),loaded.manual())
        loaded.choose(0,null,emptyList())
        val afterReset = RoleMemory.decode(loaded.encode())
        afterReset.restore(original)
        assertEquals(mapOf(0 to melo),afterReset.manual())
    }

    @Test fun ambiguousOrCorruptMemoryStaysAutomatic() {
        val memory = RoleMemory()
        memory.choose(0,baker,listOf(Turn(0,1000,0)))
        val restored = RoleMemory.decode(memory.encode())
        restored.restore(listOf(Turn(0,500,3),Turn(500,1000,4)))
        assertTrue(restored.manual().isEmpty())
        assertTrue(RoleMemory.decode("broken").manual().isEmpty())
    }
}

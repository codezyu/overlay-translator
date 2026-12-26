package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VoicePriorityTest {
    private val low = RoleVoice("vits-zh-ll",1)
    private val clear = low.copy(sid=4)
    private val woman = RoleVoice("melo-zh-en",0)
    private val available = VoicePriorityList.candidates(listOf("vits-zh-ll","melo-zh-en").map {
        VoicePackCatalog.byId(it)!!
    },ServiceDirectory(emptyList()))
    private val custom = VoicePriorityList(mapOf(VoiceType.M to listOf(clear,low),VoiceType.F to listOf(woman)))
    @Test fun persistedOrderAndDistinctAssignments() {
        val order = VoicePriorityList.decode(custom.encode())
        val plan = order.assign(listOf(2,0,1),emptyMap(),available) { if (it==1) VoiceType.F else VoiceType.M }
        assertEquals(mapOf(0 to clear,1 to woman,2 to low),plan)
        assertEquals(custom.order,order.order)
    }
    @Test fun respectsPinsAndDoesNotReserveUnavailableVoices() {
        val ids = listOf(0,1,2)
        assertEquals(mapOf(0 to low,1 to clear),custom.assign(ids,mapOf(0 to low),available) { VoiceType.M })
        assertEquals(mapOf(0 to low),custom.assign(ids,emptyMap(),mapOf(VoiceType.M to listOf(low))) { VoiceType.M })
        assertTrue(custom.assign(ids,emptyMap(),available) { null }.isEmpty())
        assertTrue(VoicePriorityList.decode("invalid").order.isEmpty())
    }
    @Test fun configuredCloudOnlyAndNoKeysInOrder() {
        val service=ServiceConfig("one","云端",ServiceKind.MIMO,key="example-secret")
        val roles=VoicePriorityList.candidates(emptyList(),ServiceDirectory(listOf(service)))
        assertTrue(roles.values.flatten().isNotEmpty())
        val json=VoicePriorityList(roles).encode()
        assertFalse(json.contains(service.key))
        val gone=VoicePriorityList.candidates(emptyList(),ServiceDirectory(listOf(service.copy(key=""))))
        assertTrue(VoicePriorityList.decode(json).assign(listOf(0),emptyMap(),gone) { VoiceType.M }.isEmpty())
    }

    @Test fun singleAndUnknownUseTheSamePriorityAsRoles() {
        val routes = custom.routes(available,emptyMap(),VoiceType.F)
        assertEquals(woman,routes.unknown.first())
        assertEquals(woman,routes.allocate(listOf(0),emptyMap()) { null }[0])
        assertEquals(clear,routes.allocate(listOf(0),emptyMap()) { VoiceType.M }[0])
        assertEquals(clear,custom.routes(available,emptyMap(),VoiceType.M).unknown.first())
        assertEquals(woman,custom.routes(mapOf(VoiceType.F to listOf(woman)),emptyMap(),VoiceType.M).unknown.first())
    }

    @Test fun knownRolesAndPinsBeforeUnknownAndFailedSid() {
        val routes = custom.routes(available,emptyMap(),VoiceType.M)
        val result = routes.allocate(listOf(0,1,2),mapOf(2 to woman)) { if(it==0) null else VoiceType.M }
        assertEquals(mapOf(0 to low,1 to clear,2 to woman),result)
        assertEquals(low,routes.next(clear,setOf(clear),emptySet()))
        assertNull(routes.next(clear,setOf(clear,low),emptySet()))
        assertEquals(low,custom.routes(mapOf(VoiceType.M to listOf(low)),emptyMap(),null).unknown.first())
    }

    @Test fun automaticNeverSelectsUnrequestedCloudOrPersonalVoices() {
        val candidates = mapOf(VoiceType.M to listOf(RoleVoice("personal-test",0),RoleVoice("cloud-test",0),low))
        val routes = VoicePriorityList().routes(candidates,mapOf(VoiceType.M to listOf(low)),null)
        assertEquals(listOf(low),routes.unknown)
        assertNull(routes.next(low,setOf(low),emptySet()))
    }
}

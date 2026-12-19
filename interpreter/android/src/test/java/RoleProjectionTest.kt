package app.interpreter.bili

import org.junit.Test
import org.junit.Assert.*

class RoleProjectionTest {
    private val jobs = ArrayDeque<Runnable>()
    private val ui = ArrayDeque<Runnable>()
    private val snapshots = mutableListOf<RoleSnapshot>()
    private val worker = RoleProjection(2,{jobs.add(it)},{ui.add(it)},snapshots::add) { fail("projection failed") }
    private val media = Track("中文",longArrayOf(0,1000,1000,2000),listOf("甲","乙"))
    private fun input(manual:Int?=null,memory:RoleMemory=RoleMemory()) = RoleRequest(
        media,"",CastConfig(max=2),false,emptyMap(),emptyMap(),emptyMap(),{ manual },memory.snapshot(),false)
    private fun work() {
        jobs.removeFirst().run()
        ui.removeFirst().run()
    }

    @Test fun coalescesHintsWithoutDroppingWindowOrLateCorrection() {
        val speakers = listOf(WindowSpeaker(0,floatArrayOf(1f,0f),2000f,listOf(Turn(0,2000,0))))
        val result = WindowResult(PcmWindow(0,FloatArray(2*16000)),speakers,emptyMap(),emptyMap(),emptyMap())
        val ack = mutableListOf<Boolean>()
        worker.update(input())
        worker.update(input(),RoleWindow(WindowPlanner().window(0),result,ack::add))
        repeat(50) { worker.update(input(it%2)) }
        assertEquals(1,jobs.size)
        work()
        assertTrue(snapshots.isEmpty())
        jobs.removeFirst().run()
        worker.update(input(0))
        ui.removeFirst().run()
        assertEquals(listOf(true),ack)
        assertTrue(snapshots.isEmpty())
        work()
        assertEquals(1,snapshots.single().revision)
        assertArrayEquals(intArrayOf(0,0),snapshots.single().ids)
        assertEquals(mapOf(0 to 2),snapshots.single().counts)
        worker.update(input())
        work()
        assertSame(snapshots.first().ids,snapshots.last().ids)
        assertTrue(jobs.isEmpty())
    }

    @Test fun staleSnapshotCannotEraseHandPickedVoiceOrCrossSessions() {
        val memory = RoleMemory()
        worker.update(input(0,memory))
        val picked = RoleVoice("local",3)
        memory.choose(0,picked,listOf(Turn(0,1000,0)))
        worker.update(input(0,memory))
        work()
        work()
        assertEquals(picked,snapshots.single().memory.manual()[0])
        worker.update(input(1))
        worker.close()
        work()
        assertEquals(1,snapshots.size)
    }
}

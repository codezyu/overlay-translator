package app.interpreter.bili

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class GoScriptQueueTest {
    private fun unexpected(): GoWork<Int> = { error("duplicate request") }

    @Test fun threeRepliesMayFinishInReverseButAreConsumedExactlyOnceInOrder() {
        val peers = CountDownLatch(2)
        val last = CountDownLatch(1)
        val count = AtomicInteger()
        GoScriptQueue<Int>().use { q ->
            val head = q.receive(10,3,{
                count.incrementAndGet()
                check(peers.await(3,TimeUnit.SECONDS))
                10
            }) { i ->
                { _ ->
                    count.incrementAndGet()
                    if (i == 11) check(last.await(3,TimeUnit.SECONDS)) else last.countDown()
                    peers.countDown()
                    i
                }
            }
            assertEquals(10,head)
            assertEquals(2,q.pending)
            assertTrue(11 in q)
            assertEquals(11,q.receive(11,1,unexpected()) { error("must drain") })
            assertEquals(12,q.receive(12,1,unexpected()) { error("must drain") })
            assertEquals(0,q.pending)
            assertEquals(3,count.get())
        }
    }

    @Test fun missedDeadlinesCanOpenUpToFourSlotsButNeverRepeatTheHead() {
        val arrived = CountDownLatch(3)
        val count = AtomicInteger()
        GoScriptQueue<Int>().use { q ->
            val first = q.receive(0,1,{
                count.incrementAndGet()
                check(arrived.await(3,TimeUnit.SECONDS))
                0
            },{ 1L }) { slot ->
                { _ ->
                    count.incrementAndGet()
                    arrived.countDown()
                    slot
                }
            }
            assertEquals(0,first)
            assertEquals(4,count.get())
            assertEquals(3,q.pending)
            assertThrows(IllegalArgumentException::class.java) { q.receive(9,5,unexpected()) { null } }
        }
    }

    @Test fun aSerialBatchDoesNotCreateAWorkerOrAskForFollowingText() {
        val owner = Thread.currentThread()
        GoScriptQueue<Int>().use { q ->
            assertEquals(8,q.receive(8,1,{ assertSame(owner,Thread.currentThread()); 8 }) { error("extra") })
            assertEquals(0,q.pending)
        }
    }

    @Test fun aSeekInvalidatesRunningPeersAndNeverReusesTheirResult() {
        val peer = CountDownLatch(1)
        val release = CountDownLatch(1)
        val discarded = CountDownLatch(1)
        GoScriptQueue<Int>().use { q ->
            assertEquals(2,q.receive(2,2,{ check(peer.await(3,TimeUnit.SECONDS)); 2 }) {
                { cancelled ->
                    peer.countDown()
                    check(release.await(3,TimeUnit.SECONDS))
                    if (cancelled()) discarded.countDown()
                    3
                }
            })
            q.reset()
            release.countDown()
            assertTrue(discarded.await(3,TimeUnit.SECONDS))
            assertEquals(44,q.receive(3,1,{44}) { null })
        }
    }

    @Test fun failuresStopGrowthAndAreReportedAtTheCorrectSlot() {
        val began = CountDownLatch(1)
        GoScriptQueue<Int>().use { q ->
            val first = q.receive(7,2,{ check(began.await(3,TimeUnit.SECONDS)); 7 }) {
                { _ -> began.countDown(); throw IllegalStateException("limited") }
            }
            assertEquals(7,first)
            val e = assertThrows(IllegalStateException::class.java) { q.receive(8,1,unexpected()) { null } }
            assertEquals("limited",e.message)
            assertEquals(0,q.pending)
        }
    }

    @Test fun speculativeContextDoesNotCrossAnUnfinishedPhrase() {
        val right = Cue(200,500,"right?")
        assertFalse(parallelBoundary(Cue(0,200,"When I"),right))
        assertFalse(parallelBoundary(Cue(0,200,"Wait..."),right))
        assertFalse(parallelBoundary(Cue(0,200,"问？",Reading(openEnd=true)),right))
        assertTrue(parallelBoundary(Cue(0,200,"He said “yes.”"),right))
        assertTrue(parallelBoundary(Cue(0,200,"嗯"),right.copy(start=1800,end=2000)))
        assertEquals(listOf("previous ｜ 前句","When I","right?"),
            parallelContext(listOf("previous ｜ 前句"),listOf(listOf(Cue(0,200,"When I")),listOf(right))))
        val many = parallelContext((1..30).map { it.toString() },listOf(listOf(right)))
        assertEquals(24,many.size)
        assertEquals("right?",many.last())
    }

    @Test fun measuredLatencyRaisesConcurrencyAndHealthyReservesPermitBatches() {
        val r = ResourceScheduler()
        val p = BatchPacer()
        fun plan(end: Long, paused: Boolean = false, waitAll: Boolean = false, rate: Double = 1.0) =
            r.scriptBudget(p,0,end,paused,rate,true,waitAll)
        assertEquals(1,plan(0).requests)
        p.completed(30_000,30_000,51_000,false)
        assertEquals(2,plan(0).requests)
        p.completed(30_000,30_000,53_000,false)
        assertEquals(3,plan(0).requests)
        p.completed(30_000,30_000,47_000,false)
        assertEquals(4,plan(0,rate=2.0).requests)
        assertEquals(1,plan(0,paused=true).requests)
        assertEquals(1,plan(0,waitAll=true).requests)
        r.playback(2,0,32_000,1.0,true,false)
        assertEquals(1,plan(240_000).requests)
        assertTrue(plan(240_000).mediaMs >= 60_000)
        r.playback(3,0,0,1.0,true,true)
        assertEquals(1,plan(0).requests)
        assertNull(r.expansionDelay(1,500,1.0))
        r.playback(4,0,0,1.0,true,false)
        assertEquals(22_500L,r.expansionDelay(1,0,1.0))
        assertEquals(22_500L,r.expansionDelay(2,0,2.0))
        assertNull(r.expansionDelay(4,0,1.0))
        p.completed(60_000,30_000,65_000,true)
        assertFalse(p.canExpand)
        assertEquals(1,plan(0).requests)
        r.memoryPressure(6)
        assertFalse(r.allowMoreText(0,1.0,false,true))
    }

    @Test fun progressReportsTheEarliestActiveSlotAndCountersOfTheLastCompletion() {
        var now = 0L
        val m = RunMetrics { now }.translation
        val late = m.start(5,6)
        val early = m.start(4,6)
        assertSame(early,m.active)
        assertEquals(2,m.count)
        now = 30L
        m.finish(late,usage=ModelUsage(52,34,22))
        assertEquals(22,m.last?.usage?.reasoning)
        assertSame(early,m.active)
        assertEquals(1,m.count)
        m.finish(early,cancelled=true)
        assertEquals(5,m.last?.slot)
        assertNull(m.active)
    }
}

package app.interpreter.bili

import org.junit.Test
import org.junit.Rule
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.Collections

class SpeechSchedulingTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun reserveStopsAtFirstHoleAndAccountsForJoinedSentences() {
        val b = LongArray(14) { it*1000L }
        assertEquals(0L,continuousAudioEnd(b,0,setOf(1,2,3,4),emptyMap()))
        assertEquals(6_000L,continuousAudioEnd(b,0,setOf(0,4,5),mapOf(0 to 2)))
        assertEquals(13_000L,continuousAudioEnd(b,6,setOf(6),emptyMap()))
    }

    @Test fun idleWorkNeedsStableHeadroomAndYieldsImmediatelyToBuffering() {
        val budget = ResourceScheduler()
        budget.update(0,16000,1.0,true,false)
        assertFalse(budget.spare)
        budget.update(1600,16000,1.0,true,false)
        assertTrue(budget.spare)
        budget.update(1700,16000,2.0,true,false)
        assertFalse(budget.spare)
        budget.measuredSpeech(11000)
        budget.update(4000,10000,1.0,true,false)
        assertTrue(budget.tight)
        budget.update(6000,44000,1.0,true,true)
        assertFalse(budget.spare)
        assertTrue(budget.tight)
        budget.update(9000,44000,1.0,true,false)
        assertFalse(budget.spare)
        budget.update(10500,44000,1.0,true,false)
        assertTrue(budget.spare)
        budget.reset()
        assertFalse(budget.spare)
    }

    @Test fun seekDiscardsLatePlanAndCleansItsFileOffTheCaller() {
        val jobs = ArrayDeque<Runnable>()
        val ui = ArrayDeque<Runnable>()
        val p = SpeechScheduler(files.root,{ jobs.add(it) },{ ui.add(it) },{ 0L })
        val t = Track("中文",longArrayOf(0,500,500,1000),listOf("甲。","乙。"))
        val demand = SpeechDemand(t,0,emptySet(),emptySet(),emptyMap(),0,true,false,
            intArrayOf(0,1),mapOf(0 to RoleVoice("local",2)),RoleVoice("default",1))
        p.submit(demand) { fail("stale") }
        assertFalse(p.available())
        jobs.removeFirst().run()
        assertEquals(1,files.root.listFiles()!!.size)
        p.invalidate()
        ui.removeFirst().run()
        assertEquals(1,files.root.listFiles()!!.size)
        jobs.removeFirst().run()
        assertEquals(0,files.root.listFiles()!!.size)
        assertTrue(p.available())
        var actual: SpeechPlan? = null
        p.submit(demand) { actual=it }
        jobs.removeFirst().run()
        ui.removeFirst().run()
        assertEquals(RoleVoice("local",2),actual!!.voice)
        assertEquals(0,actual!!.end)
    }

    @Test fun queuedCurrentBeatsPrefetchAndAutomaticAndExpiredPreviewNeverExecutes() {
        val gate = VoiceAdmission()
        gate.playback(true)
        val pool = Executors.newFixedThreadPool(5)
        val start = CountDownLatch(1)
        val release = CountDownLatch(1)
        val seen = Collections.synchronizedList(mutableListOf<String>())
        try {
            val holder = pool.submit {
                gate.run(VoicePriority.AUTOMATIC,{true}) { start.countDown(); release.await(5,TimeUnit.SECONDS) }
            }
            assertTrue(start.await(5,TimeUnit.SECONDS))
            val work = listOf(VoicePriority.AUTOMATIC,VoicePriority.PREVIEW,VoicePriority.NEXT,VoicePriority.CURRENT)
                .map { p -> pool.submit {
                    try { gate.run(p,{p!=VoicePriority.PREVIEW}) { seen.add(p.name) } }
                    catch (_: TaskCancelled) { assertEquals(VoicePriority.PREVIEW,p) }
                } }
            val deadline = System.nanoTime()+5_000_000_000
            while (gate.waiting<4 && System.nanoTime()<deadline) Thread.yield()
            assertEquals(4,gate.waiting)
            release.countDown()
            holder.get(5,TimeUnit.SECONDS)
            for (w in work) w.get(5,TimeUnit.SECONDS)
            assertEquals(listOf("CURRENT","NEXT","AUTOMATIC"),seen)
            assertEquals(0,gate.waiting)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun pausePrioritizesAnAlreadyQueuedPreviewAndResumeRestoresSpeechPriority() {
        for (playing in listOf(false,true)) {
            val gate = VoiceAdmission()
            gate.playback(!playing)
            val pool = Executors.newFixedThreadPool(3)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val order = Collections.synchronizedList(mutableListOf<VoicePriority>())
            try {
                val holder = pool.submit {
                    gate.run(VoicePriority.AUTOMATIC,{true}) {
                        entered.countDown()
                        release.await(5,TimeUnit.SECONDS)
                    }
                }
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                val speechFirst = listOf(VoicePriority.CURRENT,VoicePriority.PREVIEW)
                val jobs = speechFirst.map { p -> pool.submit { gate.run(p,{true}) { order.add(p) } } }
                val until = System.nanoTime()+5_000_000_000
                while (gate.waiting < 2 && System.nanoTime()<until) Thread.yield()
                assertEquals(2,gate.waiting)
                gate.playback(playing)
                release.countDown()
                holder.get(5,TimeUnit.SECONDS)
                jobs.forEach { it.get(5,TimeUnit.SECONDS) }
                assertEquals(if (playing) speechFirst else speechFirst.reversed(),order)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }
    }

    @Test fun measuredLatencyAndPlaybackSpeedBoundDistantLocalWork() {
        val b = ResourceScheduler()
        assertEquals(30_000L,b.horizon(1.0))
        assertEquals(45_000L,b.horizon(1.5))
        b.measuredSpeech(12_000)
        assertTrue(b.horizon(1.0)>60_000L)
        b.measuredSpeech(180_000)
        assertEquals(90_000L,b.horizon(1.0))
        val p = SpeechPrefetch({0L}) { 300_000_000L }
        fun next(limit:Long,busy:Boolean) = p.next(LongArray(16) { it*6000L },0,(0..3).toSet(),emptySet(),
            emptyMap(),0L,true,busy,limit) { false }
        assertNull(next(30_000,false))
        assertEquals(4,next(60_000,false))
        assertNull(next(60_000,true))
    }

    @Test fun automaticFailureReleasesEngineForNextUtterance() {
        val gate = VoiceAdmission()
        assertThrows(VoiceDeferred::class.java) {
            gate.run(VoicePriority.AUTOMATIC,{true}) { throw VoiceDeferred() }
        }
        assertEquals("spoken",gate.run(VoicePriority.CURRENT,{true}) { "spoken" })
    }
}

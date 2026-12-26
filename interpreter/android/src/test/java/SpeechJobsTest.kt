package app.interpreter.bili

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechJobsTest {
    @get:Rule val files = TemporaryFolder()
    private val first = RoleVoice("personal-first",0)
    private val second = RoleVoice("personal-second",0)
    private fun job(i: Int, voice: RoleVoice) = SpeechJob(i,File(files.root,"voice-$i.wav"),voice,10L)

    @Test fun twoDifferentRolesMayCompleteOutOfOrderButCannotSkipTheFirstLine() {
        val jobs = SpeechJobs()
        val scheduler = ResourceScheduler()
        val a = job(0,first)
        val b = job(1,second)
        jobs.start(a)
        assertFalse(scheduler.canSynthesize(jobs.size,false,false))
        assertFalse(scheduler.canSynthesize(jobs.size,true,true))
        assertTrue(scheduler.canSynthesize(jobs.size,true,false))
        jobs.start(b)
        assertFalse(scheduler.canSynthesize(jobs.size,true,false))
        assertThrows(IllegalStateException::class.java) { jobs.start(job(2,second)) }
        assertTrue(jobs.remove(b))
        assertTrue(jobs.active(a))
        val bounds = longArrayOf(0,1200,1200,2800)
        val q = SpeechQueue(bounds,0,0)
        assertEquals(0L,continuousAudioEnd(bounds,q.next,setOf(b.index),emptyMap()))
        assertTrue(jobs.remove(a))
        assertEquals(2800L,continuousAudioEnd(bounds,q.next,setOf(b.index,a.index),emptyMap()))
        assertEquals(0,q.next)
        q.advance()
        assertEquals(1,q.next)
    }

    @Test fun seekAndVoiceChangesInvalidateOnlyTheIntendedFile() {
        val jobs = SpeechJobs()
        val a = job(0,first)
        val b = job(1,second)
        jobs.start(a)
        jobs.start(b)
        val fallback = a.copy(file=File(files.root,"retry.wav"),rendered=RoleVoice("melo-zh-en",0))
        jobs.replace(a,fallback)
        assertFalse(jobs.remove(a))
        assertSame(fallback,jobs.byFile("retry.wav"))
        assertTrue(jobs.active(b))
        assertTrue(jobs.remove(fallback))
        val next = a.copy()
        jobs.start(next)
        assertFalse(jobs.active(a))
        assertFalse(jobs.remove(a))
        assertTrue(jobs.active(next))
    }

    @Test fun dispatchSkipsJoinedWorkButNeverEnqueuesAnotherPaidRequest() {
        val t = Track("中文",longArrayOf(0,500,510,1000,1010,1500),listOf("你","好吗？","还好。"))
        fun plan(one: RoleVoice, two: RoleVoice): SpeechPlan? {
            val system = java.util.concurrent.Executor { it.run() }
            val scheduler = SpeechScheduler(files.root,system,{ it.run() },{0L})
            val demand = SpeechDemand(t,0,emptySet(),emptySet(),mapOf(0 to 1),0,true,false,
                intArrayOf(0,0,1),mapOf(0 to one,1 to two),one,pending=mapOf(0 to one))
            var result: SpeechPlan? = null
            scheduler.submit(demand) { result=it }
            return result
        }
        val paid = RoleVoice(CloudProvider.entries.first().engine+"/id",0)
        assertNull(plan(paid,paid))
        assertEquals(2,plan(paid,first)?.index)
        assertEquals(second,plan(first,second)?.voice)
        assertEquals(paid,plan(second,paid)?.voice)
        assertFalse(ResourceScheduler.accepts(RoleVoice("",0),listOf(RoleVoice("",0))))
    }

    @Test fun independentEnginesAndPersonalFileWorkCanOverlap() {
        SpeechWorkers().use { workers ->
            val entered = CountDownLatch(4)
            val release = CountDownLatch(1)
            try {
                for (lane in listOf(workers.local,workers.alternate,workers.personal,workers.personal))
                    lane.execute { entered.countDown(); release.await(4,TimeUnit.SECONDS) }
                assertTrue(entered.await(3,TimeUnit.SECONDS))
            } finally { release.countDown() }
        }
    }

    @Test fun assignedDefaultAndFallbackAreDistinctAndDoNotStealTheOtherRole() {
        val selected = PlayingVoice(0,0,first,first,first,assigned=true)
        assertEquals("角色音色（与自动选音相同） · 甲",selected.describe { "甲" })
        val backup = selected.copy(rendered=second,reason="合成超时")
        assertEquals("合成超时 · 备用音色 · 乙",backup.describe { "乙" })
        val men = VoicePackCatalog.packs.filter { it.voiceType() == VoiceType.M }
        val local = RoleVoice(men.first().id,men.first().defaultSid())
        val alternate = backupVoice(local,setOf(first.packId),VoiceType.M,men,false,setOf(local))
        assertNotNull(alternate)
        assertNotEquals(local,alternate)
    }
}

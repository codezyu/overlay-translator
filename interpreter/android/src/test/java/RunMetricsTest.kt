package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class RunMetricsTest {
    @Test fun overlappingRequestsUseWallTimeAndBoundedRecentHistory() {
        val window = TranslationThroughput()
        window.delivered(0,53_081,30_000)
        window.delivered(2,62_192,30_000)
        window.delivered(3,36_583,30_000)
        assertEquals(1.447,window.recent!!.throughput(1.0)!!,0.001)
        assertEquals(90_000L,window.recent!!.mediaMs)
        repeat(4) { window.delivered(100_000L+10_000*it,110_000L+10_000*it,30_000) }
        assertEquals(3.0,window.recent!!.throughput(1.0)!!,0.0)
        window.clear()
        assertNull(window.recent)
    }
    @Test fun parallelStagesAreIndependentAndSnapshotsAreBounded() {
        var now = 10L
        val metrics = RunMetrics { now }
        val request = metrics.translation.start(3,7,30_000,4)
        now = 2_010
        metrics.recognition.measure(4,7,30_000) { now += 400 }
        assertEquals(400L,metrics.recognition.last?.elapsed)
        assertEquals(2_400L,metrics.translation.active?.elapsedAt(now))
        assertNull(metrics.translation.last)
        metrics.translation.finish(request)
        val old = metrics.translation.last
        assertEquals(4,old?.rows)
        repeat(1000) { metrics.translation.measure { now += 5 } }
        assertEquals(5L,metrics.translation.last?.elapsed)
        assertNull(metrics.translation.active)
        assertEquals(2_400L,old?.elapsedAt(now))
    }

    @Test fun cancellationAndLateResultsDoNotOverwriteANewTask() {
        val timer = TaskMeter { 1L }
        val a = timer.start()
        timer.clear()
        val b = timer.start()
        timer.finish(a)
        assertSame(b,timer.active)
        assertNull(timer.last)
        timer.finish(b,cancelled=true)
        assertNull(timer.active)
        assertNull(timer.last)
        assertThrows(TaskCancelled::class.java) { timer.measure { throw TaskCancelled() } }
        assertNull(timer.last)
        assertThrows(IllegalStateException::class.java) { timer.measure { error("no response") } }
        assertEquals(true,timer.last?.failed)
        assertNull(timer.active)
    }

    @Test fun lateCallbackAfterClosingCannotRearmSamplingOrSmearCpuAcrossPauses() {
        val session = SamplingSession()
        assertTrue(session.resume())
        assertFalse(session.resume())
        val key = session.token
        val readings = mutableListOf<Double?>()
        val display: (ProcessSample,Double?) -> Unit = { _,cpu -> readings.add(cpu) }
        assertTrue(session.deliver(key,ProcessSample(100,1,null),display))
        assertTrue(session.deliver(key,ProcessSample(2100,3001,null),display))
        assertEquals(listOf(null,1.5),readings)
        session.pause()
        assertFalse(session.deliver(key,ProcessSample(5000,3200,null),display))
        assertTrue(session.resume())
        assertFalse(session.deliver(key,ProcessSample(6000,3400,null),display))
        assertTrue(session.deliver(session.token,ProcessSample(6500,3500,null),display))
        assertEquals(listOf(null,1.5,null),readings)
        assertFalse(session.deliver(session.token,ProcessSample(7000,3600,null)) { _,_ -> session.pause() })
    }

    @Test fun residentPagesUseActualKernelPageSizeAndRejectCorruptCounters() {
        assertEquals(131072L,residentBytes("1200 32 6 3 0 100 0",4096))
        assertEquals(524288L,residentBytes("1200 32 6 3 0 100 0",16384))
        assertNull(residentBytes("1200 -1",4096))
        assertNull(residentBytes("",4096))
        assertNull(residentBytes("100 9223372036854775807",16384))
        assertNull(residentBytes("100 21",0))
        val point = ProcessSample(100,23,null)
        assertNull(point.coresSince(point))
        assertNull(point.coresSince(ProcessSample(20,40,null)))
    }

    @Test fun throughputIsNormalizedToTheCurrentPlaybackRate() {
        val fast = WorkSample(0,mediaMs=30_000,elapsed=15_000)
        assertEquals(2.0,fast.throughput(1.0)!!,0.0)
        assertEquals(1.0,fast.throughput(2.0)!!,0.0)
        assertEquals(0.5,fast.copy(elapsed=60_000).throughput(1.0)!!,0.0)
        assertNull(fast.copy(failed=true).throughput(1.0))
        assertNull(fast.copy(elapsed=0L).throughput(1.0))
        assertNull(fast.copy(elapsed=null).throughput(1.0))
        assertNull(fast.throughput(Double.NaN))
        assertEquals("0 毫秒",shortTime(-1))
        assertEquals("231 毫秒",shortTime(231))
        assertEquals("15.6 秒",shortTime(15_678))
        assertEquals("1 分 4 秒",shortTime(64_345))
    }

    @Test fun readingTheEngineDoesNotAdmitAnotherGpuJob() {
        val gate = VoiceAdmission()
        assertNull(gate.snapshot().active)
        gate.run(VoicePriority.CURRENT,{true}) {
            assertEquals(EngineLoad(VoicePriority.CURRENT,0),gate.snapshot())
        }
        assertNull(gate.snapshot().active)
    }

    @Test fun scriptProgressExcludesProvisionalAndRepeatedSlots() {
        val t = ScriptTimeline(61_000,slot=30_000)
        assertEquals(3,t.count)
        val line = Cue(100,800,"你好")
        t.preview(0,listOf(line))
        assertEquals(0,t.completedSlots)
        t.publish(0,listOf(line))
        t.publish(1,emptyList())
        assertEquals(2,t.completedSlots)
        t.publish(2,emptyList())
        assertEquals(t.count,t.completedSlots)
    }

    @Test fun modelOverridesCanPreventCombinedRequestsEvenOnOneAccount() {
        val d = ServiceDirectory(listOf(ServiceConfig("a","a",ServiceKind.GO,"do-not-display","fast")))
        val options = DubbingOptions(service=TextService.GO,split=AnalysisMode.GO,tone=AnalysisMode.GO,
            routes=TaskRoutes(translation="a"),splitModel="base",toneModel="base")
        val actual = d.resolve(options)
        assertTrue(actual.runtimeRoute().contains("断句与语气合并 · base"))
        assertTrue(actual.copy(toneModel="separate").runtimeRoute().contains("独立语气 · separate"))
        assertFalse(actual.runtimeRoute().contains("do-not-display"))
        val combined = d.resolve(options.copy(splitModel="",toneModel=""))
        assertTrue(combined.runtimeRoute().contains("合并请求"))
        assertTrue(TaskOptionsCodec.decode(TaskOptionsCodec.encode(combined),d).combineTone(false))
    }

    @Test fun workspaceRejectionDoesNotEchoRemoteBodyOrSuggestChangingCredentials() {
        val reason = modelAccessError(403,"Model access is disabled for fast in this workspace. Visit private-link","fast")
        assertTrue(reason.contains("工作区未启用 fast"))
        assertFalse(reason.contains("private-link"))
        assertFalse(modelAccessError(403,null,"fast").contains("未启用"))
        assertTrue(modelAccessError(401,"ignored","fast").contains("认证失败"))
    }
}

package app.interpreter.bili
import org.junit.Assert.*
import org.junit.Test

class TimingTest {
    private val bounds = longArrayOf(100, 500, 700, 1000, 1000, 1500)

    @Test fun onlyChinese() {
        assertNull(chineseRank("en-US"))
        assertNull(chineseRank("ai-en"))
        assertTrue(chineseRank("zh-Hans")!! < chineseRank("ai-zh")!!)
    }

    @Test fun finishBeforeAdvancingEvenAcrossGapsAndNewLines() {
        val q = SpeechQueue(bounds, -1, 0)
        assertFalse(q.due(99))
        for (ms in listOf(100L, 300L, 600L, 1100L, 1600L)) {
            assertTrue(q.due(ms))
            assertEquals(0, q.next)
        }
        q.advance()
        assertEquals(1,q.next)
        assertTrue(q.due(1600))
        q.advance()
        assertTrue(q.due(1600))
        q.advance()
        assertFalse(q.due(2000))
    }

    @Test fun seekReanchorsAndEarlyCompletionWaits() {
        val q = SpeechQueue(bounds, 0, 200)
        q.advance()
        assertFalse(q.due(400))
        assertTrue(q.due(700))
        assertEquals(1,SpeechQueue(bounds,-1,510).next)
        assertEquals(2,SpeechQueue(bounds,2,1200).next)
        assertFalse(SpeechQueue(bounds,-1,1800).due(1800))
    }

    @Test fun speedIsBoundedWithoutSkippingAudio() {
        val q=SpeechQueue(bounds,0,100)
        assertEquals(1.15f,q.speed(600,1.0))
        assertEquals(1.15f,q.speed(5000,1.0))
        assertEquals(2f,q.speed(600,2.0))
    }
}

class CatchUpTest {
    @Test fun pendingSpeechAfterSeekHoldsUntilNarrationCatchesUp() {
        val q = SpeechQueue(longArrayOf(0,1000,30000,35000),1,30000)
        val sync = CatchUp()
        assertEquals(0L,q.waitingLag(29000,false,true))
        assertEquals(0L,q.waitingLag(32500,false,false))
        assertEquals(VideoAction.HOLD,sync.update(q.waitingLag(32500,false,true),true,false))
        assertEquals(VideoAction.NONE,sync.update(q.waitingLag(32500,true,false),false,true))
        assertEquals(VideoAction.RESUME,sync.update(q.lag(32500,2000,4000),false,true))
        assertEquals(VideoAction.NONE,sync.update(q.waitingLag(32500,false,true),false,false))
    }

    @Test fun measureSpokenProgress() {
        val q=SpeechQueue(longArrayOf(1000,5000),0,1000)
        assertEquals(0L,q.lag(3000,2000,4000))
        assertEquals(2500L,q.lag(4500,1000,4000))
        assertEquals(1f,q.speed(4000,1.0,250))
        assertEquals(1.21f,q.speed(4000,1.0,1300),0.001f)
        assertEquals(1.35f,q.speed(4000,1.0,3100))
    }

    @Test fun accelerationAndRecoveryAreGradual() {
        val pace = VoicePace()
        assertEquals(1f,pace.approach(1.35f,0))
        assertEquals(1.02f,pace.approach(1.35f,100),0.001f)
        for (i in 2L..20L) pace.approach(1.35f,i*100)
        assertEquals(1.33f,pace.approach(1f,2100),0.001f)
        for (i in 22L..42L) pace.approach(1f,i*100)
        assertEquals(1f,pace.approach(1f,4300))
    }

    @Test fun thresholdsAndManualPause() {
        val c=CatchUp()
        assertEquals(VideoAction.NONE,c.update(2000,true,false))
        assertEquals(VideoAction.HOLD,c.update(2001,true,false))
        assertEquals(VideoAction.NONE,c.update(501,false,true))
        assertEquals(VideoAction.RESUME,c.update(500,false,true))
        assertEquals(VideoAction.NONE,c.update(0,false,true))
        assertEquals(VideoAction.NONE,c.update(3000,false,false))
        c.update(2500,true,false)
        c.cancel()
        assertEquals(VideoAction.NONE,c.update(100,false,true))
    }

    @Test fun userSeekClearsResumePermission() {
        val c=CatchUp()
        c.update(3000,true,false)
        assertEquals(VideoAction.NONE,c.update(0,false,false))
        assertFalse(c.holding)
    }
}

package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class BackgroundHandoffTest {
    @Test fun swipeBeforeFirstPlayCallbackStillTransfersPlayback() {
        val s = BackgroundSession()
        s.userPlayedInApp(12000)
        assertTrue(s.tick(true,false,false,false,"",12100).serviceWanted)
        s.leaveForeground(12150)
        assertTrue(s.backgroundWanted)
        s.notificationPaused()
        assertTrue(s.tick(true,false,false,false,"",12200).pauseVoice)
        s.notificationResumed()
        assertFalse(s.tick(false,false,false,false,"",12300).pauseVoice)
    }

    @Test fun pauseErrorOrTimeoutClearsPendingPlay() {
        for (reason in listOf("pause","error","timeout")) {
            val s = BackgroundSession()
            s.userPlayedInApp(1000)
            if (reason == "pause") s.userPausedInApp()
            val now = if (reason=="timeout") 4000L else 1100L
            val error = if (reason=="error") "NotSupportedError" else ""
            assertFalse(s.tick(true,false,false,false,error,now).serviceWanted)
            s.leaveForeground(now)
            assertFalse(s.backgroundWanted)
        }
    }

    @Test fun clockRunsWithoutNetworkButObeysPauseSpeedAndEnd() {
        val c = BackgroundClock(4000,10000,1.5,200)
        c.play(true,200)
        c.tick(1200)
        assertEquals(5500,c.position)
        c.play(false,1200)
        c.tick(41200)
        assertEquals(5500,c.position)
        c.sync(5600,41300)
        c.play(true,41300)
        c.tick(50000)
        assertTrue(c.ended)
        assertEquals(10000,c.position)
    }

    @Test fun tryBackupsAndNextAudioQualityOnlyOnce() {
        val a = BiliAudio(1,1,"mp4a","http://a.example/one",listOf("https://a.example/one","https://b.example/one"))
        val b = BiliAudio(2,2,"mp4a","https://a.example/two",listOf("file:///test"))
        assertEquals(listOf("https://a.example/one","https://b.example/one","https://a.example/two"),backgroundSources(listOf(a,b)))
    }
}

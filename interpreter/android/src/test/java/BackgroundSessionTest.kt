package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class BackgroundSessionTest {
    private fun playing(s: BackgroundSession, now: Long = 1000) =
        s.tick(paused = false, held = false, ended = false, voiceFinishing = false, playError = "", now = now)

    private fun paused(s: BackgroundSession, now: Long = 1000, held: Boolean = false,
                       ended: Boolean = false, voiceFinishing: Boolean = false, playError: String = "") =
        s.tick(paused = true, held = held, ended = ended, voiceFinishing = voiceFinishing, playError = playError, now = now)

    @Test fun leavingWhileWaitingForDubbingKeepsPlaybackIntent() {
        val session = BackgroundSession()
        playing(session)
        paused(session,held=true)
        session.leaveForeground()
        assertTrue(session.backgroundWanted)
        assertTrue(paused(session,held=true).serviceWanted)
        session.notificationPaused()
        assertTrue(paused(session).pauseVoice)
        session.notificationResumed()
        assertTrue(session.backgroundWanted)
    }

    @Test fun foregroundPlayingKeepsServiceAndLeavingStartsBackground() {
        val s = BackgroundSession()
        assertTrue(playing(s).serviceWanted)
        s.leaveForeground()
        assertTrue(s.backgroundWanted)
        val tick = paused(s)
        assertTrue(tick.serviceWanted)
        assertTrue(tick.playVideo)
        assertFalse(tick.pauseVoice)
    }

    @Test fun userPausedInForegroundNeverAutoPlaysInBackground() {
        val s = BackgroundSession()
        playing(s)
        s.userPausedInApp()
        assertFalse(paused(s).serviceWanted)
        s.leaveForeground()
        assertFalse(s.backgroundWanted)
        val tick = paused(s)
        assertFalse(tick.serviceWanted)
        assertFalse(tick.playVideo)
        assertTrue(tick.pauseVoice)
    }

    @Test fun pausedBeforeLeavingDoesNotEnterBackground() {
        val s = BackgroundSession()
        paused(s)
        s.leaveForeground()
        assertFalse(s.backgroundWanted)
        assertFalse(paused(s).serviceWanted)
    }

    @Test fun heldByCatchUpDoesNotTriggerRecovery() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        val tick = paused(s, held = true)
        assertTrue(tick.serviceWanted)
        assertFalse(tick.playVideo)
        assertFalse(tick.pauseVoice)
        assertEquals(0, s.recoveryAttempts)
    }

    @Test fun recoverySucceedsAndStopsRetrying() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        val first = paused(s, now = 1000)
        assertTrue(first.playVideo)
        assertEquals(1, s.recoveryAttempts)
        // 还在等待 play() 结果时不要重复调用
        val wait = paused(s, now = 1100)
        assertTrue(wait.serviceWanted)
        assertFalse(wait.playVideo)
        // 超过重试间隔后再试
        assertTrue(paused(s, now = 1400).playVideo)
        assertEquals(2, s.recoveryAttempts)
        // 稳定播放一段时间后才清空恢复计数
        playing(s, now = 1500)
        assertEquals(2, s.recoveryAttempts)
        playing(s, now = 2600)
        assertEquals(0, s.recoveryAttempts)
    }

    @Test fun flappingPausePlayIsBounded() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        var now = 1000L
        var plays = 0
        repeat(40) {
            if (paused(s, now = now).playVideo) plays++
            now += 100
            playing(s, now = now)
            now += 100
        }
        assertTrue(plays <= BackgroundSession.MAX_RECOVERY_ATTEMPTS)
        assertFalse(s.backgroundWanted)
        assertFalse(paused(s, now = now).serviceWanted)
    }

    @Test fun fatalPlayErrorGivesUp() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        assertTrue(paused(s, now = 1000).playVideo)
        val stop = paused(s, now = 1100, playError = "NotAllowedError")
        assertFalse(stop.serviceWanted)
        assertTrue(stop.pauseVoice)
        assertFalse(s.backgroundWanted)
        assertFalse(paused(s, now = 2000).serviceWanted)
    }

    @Test fun recoveryGivesUpAfterMaxAttempts() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        var now = 1000L
        var plays = 0
        while (s.backgroundWanted) {
            if (paused(s, now = now).playVideo) plays++
            now += 100
        }
        assertEquals(BackgroundSession.MAX_RECOVERY_ATTEMPTS, plays)
        assertTrue(now <= 1000 + BackgroundSession.RECOVERY_WINDOW_MS + 1000)
        val after = paused(s, now = now + 1000)
        assertFalse(after.serviceWanted)
        assertFalse(after.playVideo)
    }

    @Test fun endedStopsAfterVoiceFinishes() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        val finishing = paused(s, ended = true, voiceFinishing = true)
        assertTrue(finishing.serviceWanted)
        assertFalse(finishing.playVideo)
        val done = paused(s, ended = true, voiceFinishing = false)
        assertFalse(done.serviceWanted)
        assertTrue(done.pauseVoice)
        assertFalse(s.backgroundWanted)
    }

    @Test fun notificationPauseKeepsServiceAndResumeRestoresPlayback() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        s.notificationPaused()
        val pausedTick = paused(s, now = 2000)
        assertTrue(pausedTick.serviceWanted)
        assertFalse(pausedTick.playVideo)
        assertTrue(pausedTick.pauseVoice)
        assertTrue(s.keepPausedService)
        s.notificationResumed()
        assertFalse(s.userPaused)
        assertTrue(s.backgroundWanted)
        val resumeTick = paused(s, now = 2100)
        assertTrue(resumeTick.serviceWanted)
        assertTrue(resumeTick.playVideo)
    }

    @Test fun notificationPauseInForegroundDoesNotKeepService() {
        val s = BackgroundSession()
        playing(s)
        s.notificationPaused()
        assertFalse(s.keepPausedService)
        val tick = paused(s, now = 2000)
        assertFalse(tick.serviceWanted)
        // 回前台后再进后台也不会因旧的通知暂停而拉起服务
        s.enterForeground()
        s.leaveForeground()
        assertFalse(paused(s, now = 3000).serviceWanted)
    }

    @Test fun returningToForegroundClearsBackgroundRecovery() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        assertTrue(paused(s, now = 1000).playVideo)
        s.enterForeground()
        assertFalse(s.backgroundWanted)
        val tick = paused(s, now = 1200)
        assertFalse(tick.serviceWanted)
        assertFalse(tick.playVideo)
        // 回前台后用户或页面重新播放会清除暂停意图并重新启动服务
        assertTrue(playing(s, now = 1300).serviceWanted)
        assertFalse(s.userPaused)
        assertEquals(0, s.recoveryAttempts)
    }

    @Test fun foregroundPlayingClearsStalePauseIntent() {
        val s = BackgroundSession()
        s.userPausedInApp()
        assertTrue(s.userPaused)
        playing(s)
        assertFalse(s.userPaused)
        s.leaveForeground()
        assertTrue(s.backgroundWanted)
    }

    @Test fun resetClearsEverything() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        paused(s, now = 1000)
        s.notificationPaused()
        s.reset()
        assertTrue(s.foreground)
        assertFalse(s.userPaused)
        assertFalse(s.keepPausedService)
        assertFalse(s.backgroundWanted)
        assertFalse(s.lastPlaying)
        assertEquals(0, s.recoveryAttempts)
    }

    @Test fun abandonedBackgroundStopsService() {
        val s = BackgroundSession()
        playing(s)
        s.leaveForeground()
        s.abandonBackground()
        val tick = paused(s, now = 1000)
        assertFalse(tick.serviceWanted)
        assertFalse(tick.playVideo)
    }
}

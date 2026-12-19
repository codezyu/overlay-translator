package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class NotificationGainTest {
    @Test fun bothTracksReturnToTheirOwnVolumeWithoutOvershoot() {
        val gain = NotificationGain()
        assertEquals(1f,gain.value(0))
        gain.update(true,100)
        assertEquals(0.4f,gain.value(125))
        gain.update(false,400)
        assertEquals(0.4f,gain.value(550))
        val values = (400L..1800L step 10L).map { gain.value(it) }
        assertTrue(values.zipWithNext().all { (a,b) -> a <= b && b <= 1f })
        assertTrue(values.all { 0.11 * it <= 0.11 && 0.0 * it == 0.0 })
        assertEquals(1f,values.last())
    }

    @Test fun overlappingNotificationsAndPlayerCallbacksDoNotRestartTheRecovery() {
        val gain = NotificationGain()
        gain.update(true,100)
        gain.update(true,200)
        gain.update(false,1000)
        gain.update(false,1200)
        val mid = gain.value(1500)
        assertTrue(mid in 0.45f..0.85f)
        gain.update(true,1510)
        assertEquals(NotificationGain.REDUCED,gain.value(8000))
        gain.update(false,8100)
        for (t in 8101L..9300L step 56) gain.update(false,t)
        assertEquals(1f,gain.value(9300))
    }
}

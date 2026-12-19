package app.interpreter.bili
import org.junit.Assert.*
import org.junit.Test

class ResumePointTest {
    @Test fun loadingDoesNotErasePause() {
        val r = ResumePoint(1671000)
        assertNull(r.update(0,false,true))
        assertEquals(1671000L,r.pending)
        assertNull(r.update(1671000,false,true,true))
        assertEquals(0L,r.pending)
        assertEquals(1671220L,r.update(1671220,false,true))
        assertNull(r.update(1671220,false,true))
    }
    @Test fun checkpointAndFinish() {
        val r = ResumePoint(0)
        assertNull(r.update(4000,false,false))
        assertEquals(5000L,r.update(5000,false,false))
        assertEquals(0L,r.update(6200,true,false))
        assertNull(r.update(6200,true,true))
    }
    @Test fun explicitRewindClearsSavedPosition() {
        val r = ResumePoint(120000)
        assertEquals(0L,r.update(0,false,true,true))
        assertEquals(0L,r.pending)
    }
    @Test fun automaticSeekAndZeroOnPausedReloadCannotEraseTheBookmark() {
        val r = ResumePoint(224000)
        for (ms in listOf(0L,224000L,0L,120L,224000L)) {
            assertTrue(r.awaitingPlayer(ms,true,false,false,false,false,false))
        }
        assertTrue(r.awaitingPlayer(0,false,true,false,false,false,false))
        assertTrue(r.awaitingPlayer(300,false,false,false,false,false,false))
        assertFalse(r.awaitingPlayer(224070,false,false,false,false,false,false))
        assertEquals(224000L,r.pending)
        assertNull(r.update(224070,false,false))
        assertEquals(0L,r.pending)
    }
    @Test fun userRewindInvalidBookmarkOrEndedVideoCanFinishRestoration() {
        val r = ResumePoint(224000)
        assertFalse(r.awaitingPlayer(0,true,false,false,true,false,false))
        assertFalse(r.awaitingPlayer(0,true,false,false,false,true,false))
        assertFalse(r.awaitingPlayer(0,true,false,true,false,false,false))
        assertFalse(r.awaitingPlayer(1000,false,false,false,false,false,true))
        assertEquals(0L,r.update(0,false,true,true))
        assertFalse(r.awaitingPlayer(0,true,false,false,false,false,false))
    }
}

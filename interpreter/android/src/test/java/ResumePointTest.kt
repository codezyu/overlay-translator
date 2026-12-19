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
}

package app.interpreter.bili
import org.junit.Assert.*
import org.junit.Test

class TimingTest {
    @Test fun onlyChinese() {
        assertNull(chineseRank("en-US"))
        assertNull(chineseRank("ai-en"))
        assertTrue(chineseRank("zh-Hans")!! < chineseRank("ai-zh")!!)
    }
    @Test fun boundsAndSeek() {
        assertNull(align(2000,1000,3000,999,1.0))
        assertNull(align(2000,1000,3000,3000,1.0))
        assertEquals(Alignment(1.5f,1500),align(3000,1000,3000,2000,1.0))
        assertEquals(Alignment(1f,0),align(2000,1000,3000,1000,1.0))
    }
    @Test fun noReplayDuringGaps() {
        assertNull(align(900,1000,3000,2100,1.0))
        assertEquals(Alignment(1.5f,300),align(900,1000,3000,1300,1.5))
    }
}

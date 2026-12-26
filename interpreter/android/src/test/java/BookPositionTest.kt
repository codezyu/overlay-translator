package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class BookPositionTest {
    @Test fun repeatedParagraphsAndSilentTextKeepTheirOriginalOffsets() {
        val body = "  重复。\n……\n重复。\n\n结尾  "
        val lines = readingLines(body)
        assertEquals(listOf("重复。","重复。","结尾"),lines)
        val ranges = readingRanges(body,lines)
        assertEquals(lines,ranges.map { body.substring(it) })
        assertEquals(body.lastIndexOf("重复。"),ranges[1].first)
        assertTrue(readingRanges("……",emptyList()).isEmpty())
    }

    @Test fun resumeUsesRelativePositionAfterVoiceChange() {
        assertEquals(2500,resumeMillis(0.25f,10000))
        assertEquals(1500,resumeMillis(0.25f,6000))
        assertEquals(999,resumeMillis(1f,1000))
        assertEquals(0,resumeMillis(Float.NaN,1000))
        assertEquals(0,resumeMillis(-1f,1000))
        assertEquals(0,resumeMillis(0.5f,-1))
    }
}

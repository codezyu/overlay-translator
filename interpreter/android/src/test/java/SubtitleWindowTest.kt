package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class SubtitleWindowTest {
    @Test fun emptyTrackHasNoWindow() {
        assertTrue(subtitleWindow(0, 0).isEmpty())
        assertTrue(subtitleWindow(3, 0).isEmpty())
    }

    @Test fun shortTrackIsRenderedWhole() {
        assertEquals(0..4, subtitleWindow(0, 5))
        assertEquals(0..4, subtitleWindow(2, 5))
        assertEquals(0..4, subtitleWindow(99, 5))
    }

    @Test fun windowCentersOnFocusAndStaysInBounds() {
        assertEquals(40..60, subtitleWindow(50, 100))
        assertEquals(0..20, subtitleWindow(0, 100))
        assertEquals(0..20, subtitleWindow(-1, 100))
        assertEquals(79..99, subtitleWindow(99, 100))
        assertEquals(79..99, subtitleWindow(90, 100))
        assertEquals(70..90, subtitleWindow(80, 100))
        assertTrue(50 in subtitleWindow(50, 100))
    }

    @Test fun windowSizeIsBounded() {
        val range = subtitleWindow(500, 1000, half = 6)
        assertEquals(13, range.count())
        assertEquals(494..506, range)
    }
}

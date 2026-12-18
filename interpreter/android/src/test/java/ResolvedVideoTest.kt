package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class ResolvedVideoTest {
    @Test fun shareParametersDoNotMixParts() {
        val bv = "BV19DCXzcEMD"
        assertEquals(resolutionKey(bv),resolutionKey("https://www.bilibili.com/video/$bv?p=1&share=abc"))
        assertNotEquals(resolutionKey(bv),resolutionKey("$bv?p=2"))
        assertEquals("short-Example",resolutionKey("分享 https://b23.tv/Example?t=1"))
    }

    @Test fun rememberSubtitlesAndNoSubtitles() {
        assertNull(decodeSnapshot(subtitleSnapshot(null)))
        val input = SubtitleInput(Track("en",longArrayOf(10,20),listOf("hello")),false,"track")
        val loaded = requireNotNull(decodeSnapshot(subtitleSnapshot(input)))
        assertEquals(input.track.lines,loaded.track.lines)
        assertArrayEquals(input.track.bounds,loaded.track.bounds)
        assertEquals(input.key,loaded.key)
    }
}

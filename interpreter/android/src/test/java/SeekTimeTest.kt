package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class SeekTimeTest {
    @Test fun acceptsClockOrSecondsForShortAndLongVideos() {
        assertEquals(0L,parseSeekTime("0"))
        assertEquals(32000L,parseSeekTime(" 32 "))
        assertEquals(754000L,parseSeekTime("12:34"))
        assertEquals(3723000L,parseSeekTime("1：02：03"))
        assertEquals(3723000L,parseSeekTime("62:03"))
        assertEquals(3723000L,parseSeekTime("1:2:3"))
        assertEquals(3723000L,parseSeekTime("3723"))
        assertEquals(4350000L,parseSeekTime("72 : 30"))
    }

    @Test fun rejectsOverflowInvalidFieldsAndUnsupportedSyntax() {
        for (s in listOf("", "-1", "+2", ":12", "00:", "1::3","2:03:04:05","12:60","1:60:00",
            "12:001","9.2","1e3","NaN","9999999999999999999999999","2147483647:00","3;alert()")) {
            assertNull(s,parseSeekTime(s))
        }
    }

    @Test fun draggingScrubsOnlyOnReleaseAndCannotJumpToAnEndedVideo() {
        val preview=SeekPreview()
        preview.begin(3)
        for (n in 4..70) preview.move(n)
        assertEquals(70,preview.second)
        assertTrue(preview.dragging)
        assertEquals(70000L,preview.finish(false,72000))
        assertFalse(preview.dragging)
        assertNull(preview.finish(false,72000))
        preview.begin(45)
        assertNull(preview.finish(true,72000))
        preview.begin(72)
        assertNull(preview.finish(false,72000))
        assertEquals(71,lastSeekSecond(72000))
        assertEquals(72,lastSeekSecond(72001))
        assertEquals(0,lastSeekSecond(0))
    }

    @Test fun seekInvalidatesOldPollAndBookmarkWithoutAutoplayingPausedVideo() {
        val p = PlaybackSession()
        val old = p.beginPoll(10)!!
        p.cancelHold()
        assertFalse(p.accept(old))
        val r = ResumePoint(156000)
        assertEquals(0L,r.update(0,false,true,true))
        assertEquals(0L,r.pending)
        val seek = p.playerScript(PlayerScript.seek(64000,false),0.12,0.0)
        assertTrue(seek.contains("v.currentTime=64.0"))
        assertTrue(seek.contains("const resume=false"))
        assertTrue(seek.contains("if(!resume)v.pause()"))
        assertTrue(seek.contains("if(resume && v.paused)"))
        assertTrue(PlayerScript.seek(900,true).contains("wasHeld"))
        assertThrows(IllegalArgumentException::class.java) { PlayerScript.seek(-1,false) }
    }
}

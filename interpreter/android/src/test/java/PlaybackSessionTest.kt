package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class PlaybackSessionTest {
    @Test fun onlyCurrentPollCanAdvanceTime() {
        val session = PlaybackSession()
        val a = session.beginPoll(0)!!
        assertNull(session.beginPoll(100))
        val b = session.beginPoll(1_000)!!
        assertFalse(session.accept(a))
        assertTrue(session.accept(b))
        assertFalse(session.accept(b))
        val c = session.beginPoll(1_100)!!
        session.useNativeClock(true)
        assertFalse(session.accept(c))
        assertNull(session.beginPoll(5_000))
        session.useNativeClock(false)
        val d = session.beginPoll(5_100)!!
        session.cancelHold()
        assertFalse(session.accept(d))
        val e = session.beginPoll(5_200)!!
        session.reset()
        assertFalse(session.accept(e))
    }

    @Test fun binarySearchMatchesLastStartedIntervalIncludingGapsAndEqualStarts() {
        val r = Random(77)
        repeat(100) {
            val starts = List(r.nextInt(0,100)) { r.nextLong(0,200) }.sorted()
            val bounds = LongArray(starts.size*2) { i -> starts[i/2]+if (i%2==1) r.nextLong(1,30) else 0L }
            for (time in -1L..230L) {
                val ix = starts.indexOfLast { it <= time }
                assertEquals(if (ix>=0 && time < bounds[ix*2+1]) ix else -1, activeLine(bounds,time))
            }
        }
    }

    @Test fun waitAllAndOriginalShareTheSameReadinessPolicy() {
        val session = PlaybackSession()
        val script = ScriptTimeline(120000)
        assertTrue(session.scriptReady(null,0,true,false))
        assertFalse(session.scriptReady(null,0,false,false,hasTrack=false))
        assertTrue(session.scriptReady(null,0,false,true,hasTrack=false))
        assertTrue(session.scriptReady(null,0,false,false,hasTrack=true))
        assertFalse(session.scriptReady(script,0,false,false))
        script.publish(0,listOf(Cue(100,300,"你好。")))
        assertTrue(session.scriptReady(script,200,false,false))
        assertFalse(session.scriptReady(script,200,true,false))
        assertTrue(session.scriptReady(script,200,true,true))
        assertFalse(session.scriptReady(script,70000,true,true))
    }

    @Test fun pasteShareCardReplacesOldLinkWithoutBreakingTyping() {
        val old = "https://b23.tv/zzz"
        for (next in listOf("BV1amYt6SEVQ","【视频标题】 https://b23.tv/abc123","https://www.bilibili.com/video/BV1amYt6SEVQ?p=2")) {
            assertEquals(next,replacementLink(old+next,old.length,next.length))
            assertEquals(next,replacementLink(next+old,0,next.length))
            assertNull(replacementLink(next,0,next.length))
        }
        assertNull(replacementLink(old+"?p=3",old.length,4))
        assertNull(replacementLink(old+"1",old.length,1))
    }

    @Test fun provisionalToneNeverPublishesAnOpenTailOrRestartsSpeech() {
        val timeline = ScriptTimeline(120000)
        val rows = listOf(Cue(0,900,"对吧？"),Cue(1100,1800,"刚才",Reading(openEnd=true)))
        timeline.preview(0,rows)
        val shown = timeline.view(0)!!
        assertFalse(timeline.complete)
        assertEquals(listOf("对吧？"),shown.lines)
        assertFalse(timeline.ready(1200))
        timeline.publish(0,rows.map { it.copy(reading=it.reading.copy(tone="question",pause=200,speed=1.05)) })
        val updated = timeline.view(0)!!
        assertTrue(shown.acceptsExtension(updated))
        assertEquals("question",updated.readings[0].tone)
        assertFalse(shown.acceptsExtension(updated.copy(lines=listOf("改了。"))))
        assertFalse(shown.acceptsExtension(updated.copy(readings=listOf(Reading(join=true)))))
        timeline.publish(1,listOf(Cue(60010,60220,"是的。")))
        assertTrue(timeline.complete)
        assertEquals(3,timeline.view(0)!!.lines.size)
    }

    @Test fun commandsNeverReusePollOrLeaveBehindAnOldVolumeOrResumePoint() {
        val p = PlaybackSession()
        val poll = p.playerScript("",0.15,40.0)
        assertSame(poll,p.playerScript("",0.15,40.0))
        assertTrue(p.playerScript("v.pause()",0.15,40.0).contains("v.pause()"))
        assertNotEquals(poll,p.playerScript("",0.0,40.0))
        assertNotEquals(poll,p.playerScript("",0.15,0.0))
    }
}

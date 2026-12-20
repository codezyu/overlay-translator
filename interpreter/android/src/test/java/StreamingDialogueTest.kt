package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class StreamingDialogueTest {
    private val before = Cue(11_500,22_300,"What's next?")
    private val incomplete = Cue(22_500,30_000,"The researcher has built.")
    private val next = Cue(30_100,60_000,"A global network of observers. How does it work? We start with measurements, and then we compare.")
    private val front = listOf(before,incomplete)
    private fun flow() = StreamingDialogue(FAST_SLOT,3,true)

    @Test fun falseAsrPeriodDefersTheSourceAndOnlyConsumesOneClause() {
        val stream = flow()
        val head = stream.packet(0,front,emptyList())
        assertEquals(listOf(before),head.ready)
        assertEquals(listOf(incomplete),head.tail)
        val middle = stream.packet(1,listOf(next),front)
        assertEquals("The researcher has built A global network of observers.",middle.ready.first().text)
        assertEquals(22_500L,middle.ready.first().start)
        assertEquals(middle.ready.first().end,middle.ready[1].start)
        assertTrue(middle.ready[1].text.startsWith("How does it work?"))
        assertTrue(middle.tail.single().text.endsWith("then we compare."))
        assertEquals("How does it work? We start with measurements, and then we compare.",
            (middle.ready.drop(1)+middle.tail).joinToString(" ") { it.text })
        val last = stream.packet(2,listOf(Cue(60_050,64_710,"The samples.")),listOf(next))
        assertEquals(64_710L,last.ready.last().end)
        assertTrue(last.tail.isEmpty())
        assertTrue(last.ready.single().text.contains("compare The samples"))
        assertEquals("The researcher has built.",incomplete.text)
        assertEquals(30_100L,next.start)
    }

    @Test fun seekAndReopenDoNotDependOnThePreviousRequestOrItsCompletionOrder() {
        val resume = flow().packet(1,listOf(next),front)
        val stream = flow()
        stream.packet(0,front,emptyList())
        assertEquals(resume,stream.packet(1,listOf(next),front))
        assertEquals(resume,stream.packet(1,listOf(next),front))
        val timeline = ScriptTimeline(90_000L,slot=FAST_SLOT)
        timeline.defer(0,incomplete.start)
        timeline.publish(0,listOf(before))
        assertTrue(timeline.ready(incomplete.start-1))
        assertFalse(timeline.ready(incomplete.start))
        assertFalse(timeline.ready(28_000))
        assertEquals(listOf(before.text),timeline.view(28_000)!!.lines)
        timeline.preview(1,resume.ready)
        assertTrue(timeline.ready(28_000))
        assertTrue(timeline.view(28_000)!!.lines[1].contains("network"))
        timeline.discardPreview()
        assertFalse(timeline.ready(28_000))
        timeline.publish(1,resume.ready)
        assertTrue(timeline.ready(28_000))
        assertEquals(1,timeline.view(30_100)!!.lines.count { it.contains("network") })
    }

    @Test fun silenceAnotherRoleAndAnExplicitNewTurnKeepSeparateBoundaries() {
        val tail = listOf(incomplete)
        for (other in listOf(next.copy(start=31_900),next.copy(text="— No, it was different."))) {
            assertEquals(tail+other,resumeDialogue(tail,listOf(other),true))
        }
        assertEquals(tail+next,resumeDialogue(tail,listOf(next),true) { if (it.start<30_000) 0 else 1 })
        assertEquals(tail,resumeDialogue(tail,emptyList(),true))
        val question = incomplete.copy(text="Who made this?")
        assertTrue(splitDialogueWindow(listOf(question),FAST_SLOT,false,true).tail.isEmpty())
        val longPause = incomplete.copy(end=24_000)
        assertTrue(splitDialogueWindow(listOf(longPause),FAST_SLOT,false,true).tail.isEmpty())
    }

    @Test fun authoredPeriodsAndUnfinishedCaptionsAreDifferent() {
        assertEquals(front,splitDialogueWindow(front,FAST_SLOT,false,false).ready)
        val raw = listOf(before,Cue(27_000,28_100,"It takes"),Cue(28_200,29_300,"only"))
        val packet = splitDialogueWindow(raw,FAST_SLOT,false,false)
        assertEquals(listOf(before),packet.ready)
        assertEquals(raw.drop(1),packet.tail)
        val next = Cue(30_010,31_500,"a second.")
        val resumed = resumeDialogue(packet.tail,listOf(next),false)
        assertEquals(listOf("It takes","only a second."),resumed.map { it.text })
        assertEquals(raw,splitDialogueWindow(raw,FAST_SLOT,true,false).ready)
    }

    @Test fun explicitAbbreviationsDoNotCutOffNamesAndNumbers() {
        val right = Cue(30_020,39_800,"Dr. Sun and 3.5 million others. What happened?")
        val rows = resumeDialogue(listOf(incomplete),listOf(right),true)
        assertEquals(2,rows.size)
        assertTrue(rows.first().text.endsWith("Dr. Sun and 3.5 million others."))
        assertEquals("What happened?",rows.last().text)
    }

    @Test fun batchValidationUsesRealPacketsInsteadOfClockBoundaries() {
        val counts = listOf(0,2,0,3,1)
        assertEquals(setOf(2,5),packetBoundaries(counts))
        val groups = partitionTranslation(listOf(2,1,2,1).map { RenderedCue("好","好",sourceCount=it) },counts)
        assertEquals(counts,groups.map { it.coverage() })
        assertTrue(packetBoundaries(listOf(0,0,2,0)).isEmpty())
    }

    @Test fun heldSpeechBlocksTheClockEvenForAnEmptyFirstPacket() {
        val t = ScriptTimeline(60_000,slot=FAST_SLOT)
        t.defer(0,350)
        t.publish(0,emptyList())
        assertTrue(t.ready(349))
        assertFalse(t.ready(350))
        t.publish(1,listOf(Cue(350,32200,"完整句。")))
        assertTrue(t.ready(350))
        assertTrue(t.complete)
        assertEquals(listOf("完整句。"),t.view(450)!!.lines)
    }
}

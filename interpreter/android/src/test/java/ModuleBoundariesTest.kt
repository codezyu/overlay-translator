package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class ModuleBoundariesTest {
    @Test fun sameAsFullMatchAfterSeekGapsHintsAndChangingCaptions() {
        val timeline = SpeakerTimeline(2)
        val ranges = mutableListOf<LongArray>()
        val turns = mutableListOf<Turn>()
        val plan = WindowPlanner()
        val bounds = LongArray(700) { i -> (i/2)*320L + if (i%2==0) 0 else 740 }
        for (index in listOf(0,3,1,2,4)) {
            val window = plan.window(index)
            val a = window.retainedStartMs
            val b = window.retainedEndMs
            val segment = Turn(a,b,5)
            timeline.commit(window,listOf(WindowSpeaker(5,floatArrayOf(1f,0f),(b-a).toFloat(),listOf(segment))))
            ranges.add(longArrayOf(a,b))
            turns.add(Turn(a,b,0))
            for (end in listOf(false,false,true,false)) {
                val reference = SpeakerMatcher.assign(bounds,turns) { s,e -> end || coveredBy(ranges,s,e) }
                val actual = timeline.assign(bounds,end)
                assertArrayEquals(reference,actual)
                actual.fill(9)
                assertArrayEquals(reference,timeline.assign(bounds.copyOf(),end))
            }
            bounds[0] += 30
        }
    }

    @Test fun correctionAndMergeStayOutOfAcousticEvidence() {
        val t = Track("中文",longArrayOf(0,1000,1000,2000),listOf("你好","再见"))
        val local = intArrayOf(0,1)
        val role = RoleResolver.resolve(t,"",CastConfig(max=2),local, emptyMap(),mapOf(1 to 0),
            { if (it==0) 1 else null },{ "角色" })
        assertArrayEquals(intArrayOf(0,0),role.ids)
        assertEquals(listOf(0,1),role.votes[0])
        assertArrayEquals(intArrayOf(0,1),local)
    }

    @Test fun manualChoiceOverridesConflictingGoHint() {
        val t = Track("中文",longArrayOf(0,1000,1000,2000),listOf("你读书吗？","我读。"),embeddedChinese=true)
        val role = RoleResolver.resolve(t,"访谈",CastConfig(CastMode.GO,2,2),intArrayOf(-1,-1),
            mapOf(CueTime(1000,2000) to CastHint(1,100,"乙")), emptyMap(),{ 0 },{ "甲" })
        assertArrayEquals(intArrayOf(0,0),role.ids)
        assertTrue(role.votes.isEmpty())
    }

    @Test fun disablingSampleCollectionKeepsSpeakerTurns() {
        val pcm = PcmWindow(0,FloatArray(96000))
        val sp = WindowSpeaker(0,null,6000f,listOf(Turn(0,6000,0)),longArrayOf(0,6000))
        val r = SpeakerSampleSelector.collect(pcm,listOf(sp),false,true) { false }
        assertEquals(listOf(sp),r.speakers)
        assertTrue(r.deep.isEmpty() && r.references.isEmpty())
    }

    @Test fun priorityAndDiskBudgetAreIndependentOfSelection() {
        var time = 0L
        var calls = 0
        val policy = SpeechPrefetch({ time }) { calls++; if (time == 0L) 0 else 200_000_000L }
        fun next(count:Int, cloud:Boolean=false, playing:Boolean=true, busy:Boolean=false) =
            policy.next(LongArray(20) { it*3000L },0,(0 until count).toSet(),emptySet(),emptyMap(),0,playing,busy) { cloud }
        assertEquals(3,next(3))
        assertNull(next(1,true,false))
        assertNull(next(4,true))
        assertNull(next(4,busy=true))
        assertEquals(0,calls)
        assertNull(next(4))
        time=900
        assertNull(next(4))
        assertEquals(1,calls)
        time=1000
        assertEquals(4,next(4))
        assertEquals(2,calls)
    }
}

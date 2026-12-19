package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class DeepSampleTest {
    private fun speech(seconds:Int) = FloatArray(seconds*16000) {
        if (it/800%4==0) .005f else .12f
    }
    @Test fun skipsIntroAndConstantBed() {
        assertTrue(deepSamples(PcmWindow(0,speech(10)),listOf(Turn(0,10000,0))).isEmpty())
        val bed = PcmWindow(30000,FloatArray(160000){.14f})
        assertTrue(deepSamples(bed,listOf(Turn(30000,40000,0))).isEmpty())
    }
    @Test fun scoresAndComparesRealDuration() {
        val clips = deepSamples(PcmWindow(30000,speech(12)),listOf(Turn(30000,42000,1)))
        assertEquals(3,clips.size)
        assertTrue(beatsReference(clips.first(),wav16(speech(3))))
        assertFalse(beatsReference(clips.first(),wav16(speech(8))))
        assertTrue(clips.all { it.pcm.size==128000 })
    }

    private val current = PersonalVoice("personal-test","访谈",VoiceType.M,
        "01:19 · 访谈","role:deep",false,6.0,50.0)

    @Test fun continuousUpgradeNeedsARealGainOverLatestSample() {
        val next = DeepSample(speech(7),120000,55.0)
        assertTrue(canImprove(next,current,false))
        assertFalse(canImprove(next.copy(quality=54.99),current,false))
        assertFalse(canImprove(next.copy(pcm=speech(5)),current,false))
        val improved = current.copy(quality=next.quality,seconds=7.0)
        assertFalse(canImprove(next.copy(quality=59.0),improved,false))
        assertTrue(canImprove(next.copy(quality=60.0),improved,false))
    }

    @Test fun favoriteAndAssignedVoicesAreProtected() {
        val best = DeepSample(speech(8),60000,67.0)
        assertFalse(canImprove(best,current.copy(favorite=true),false))
        assertFalse(canImprove(best,current,true))
        assertTrue(selectionUses(current.id,mapOf("engine" to localEngine(current.id))))
        assertTrue(selectionUses(current.id,mapOf("cast-voice-1" to current.id+":0")))
        assertTrue(selectionUses(current.id,mapOf("roles-v1-video" to """[{"pack":"personal-test"}]""")))
        assertFalse(selectionUses(current.id,mapOf("engine" to "local:other")))
    }

    @Test fun legacySamplesCanBeScoredFromTheirWav() {
        val x = speech(6)
        val decoded = referencePcm(wav16(x))
        assertEquals(x.size,decoded.size)
        assertEquals(sampleQuality(x),sampleQuality(decoded),0.1)
        assertEquals(100,qualityPoints(68.0))
        assertEquals(0,qualityPoints(0.0))
        assertTrue(qualityPoints(sampleQuality(decoded)) in 1..100)
    }
}

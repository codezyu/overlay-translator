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
}

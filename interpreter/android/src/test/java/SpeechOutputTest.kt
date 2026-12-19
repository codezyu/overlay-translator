package app.interpreter.bili

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SpeechOutputTest {
    @Test fun balancesQuietPhraseAndKeepsPauses() {
        val mixed = ShortArray(40000) { when {
            it < 16000 -> 400
            it < 24000 -> 0
            else -> 3600
        } }
        balancePcm(mixed,16000)
        assertTrue(mixed[8000] > 1000)
        assertTrue(mixed[32000] < mixed[8000]*4)
        assertTrue(mixed.slice(16000 until 24000).all { it.toInt()==0 })
        assertEquals(ShortArray(2000).toList(),trimQuietEdges(ShortArray(2000),16000).toList())
    }
    @Test fun differentSpeakersConvergeAcrossSampleRates() {
        for (rate in listOf(16000,22050,24000,44100)) {
            val quiet = ShortArray(rate){ 350 }
            val loud = ShortArray(rate){ 12000 }
            balancePcm(quiet,rate)
            balancePcm(loud,rate)
            assertArrayEquals(loud,quiet)
            assertEquals(3000,quiet[rate/2].toInt())
        }
    }
    @Test fun trimRetainsMarginsAndUpdatesWavSizes() {
        val file = File.createTempFile("speech",".wav")
        try {
            file.writeBytes(wav16(FloatArray(48000){ if (it in 16000 until 32000) .1f else 0f }))
            assertTrue(SpeechOutput.prepare(file))
            val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(44+(16000+1200+1600)*2,b.capacity())
            assertEquals(b.capacity()-8,b.getInt(4))
            assertEquals(b.capacity()-44,b.getInt(40))
        } finally { file.delete() }
    }
    @Test fun dialogueDoesNotDriftOrBridgeSceneGaps() {
        val q = DialogueTiming()
        val bounds = longArrayOf(0,3000,3100,4800,7000,8500)
        assertFalse(q.ready(bounds,1,2900,true))
        q.complete(0,1500,200)
        assertFalse(q.ready(bounds,1,2249,true))
        assertTrue(q.ready(bounds,1,2250,true))
        assertFalse(q.ready(bounds,1,2250,false))
        assertTrue(q.ready(bounds,1,2750,false))
        q.complete(1,4000,0)
        assertFalse(q.ready(bounds,2,6900,true))
        assertTrue(q.ready(bounds,2,7000,true))
    }
    @Test fun frameDropsExpireAndResetOnNavigation() {
        val video = VideoHealth()
        assertFalse(video.dropping(1000,10))
        assertTrue(video.dropping(3100,20))
        assertFalse(video.dropping(6400,20))
        assertFalse(video.dropping(6700,0))
    }
}

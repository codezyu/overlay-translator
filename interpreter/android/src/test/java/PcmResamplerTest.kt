package app.interpreter.bili

import java.nio.ShortBuffer
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class PcmResamplerTest {
    // Independent reference for the old decode -> downmix in full -> resample path.
    @Test fun streamingIsBitIdenticalAcrossPacketSizesTimestampsAndRates() {
        val rand = Random(2787)
        for (hz in listOf(8000,16000,22050,24000,44100,48000)) {
            for (channels in listOf(1,2,4)) for (firstUs in listOf(-3001L,0L,103L,5015487L)) {
                val start = if (firstUs<1000) 0L else 5045L
                val end = start+143L
                val resample = PcmResampler(start,end)
                val pcm = mutableListOf<Float>()
                var t0 = -1L
                var seen = 0
                repeat(23) {
                    val count = rand.nextInt(1,520)
                    val at = firstUs+seen*1_000_000L/hz
                    val data = ShortArray(channels*count) { rand.nextInt().toShort() }
                    for (f in 0 until count) {
                        val time = at+f*1_000_000L/hz
                        if (time !in 0L..end*1000+50_000L) continue
                        if (t0<0L) t0 = time
                        val sum = (0 until channels).sumOf { c -> data[f*channels+c].toInt() }
                        pcm.add(sum/(32768f*channels))
                    }
                    resample.accept(ShortBuffer.wrap(data),at,count,hz,channels)
                    seen+=count
                }
                val full = FloatArray(((end-start)*16).toInt()) { n ->
                    val pos = (start+n/16.0-t0/1000.0)*hz/1000.0
                    val i = kotlin.math.floor(pos).toInt()
                    val f = (pos-i).toFloat()
                    when {
                        i !in pcm.indices -> 0f
                        i == pcm.lastIndex -> pcm[i]
                        else -> pcm[i]*(1f-f) + pcm[i+1]*f
                    }
                }
                assertArrayEquals("hz=$hz channels=$channels first=$firstUs",full,resample.finish(hz).samples,0f)
            }
        }
        assertEquals(0,PcmResampler(0,1000).finish(0).samples.size)
    }

    @Test fun reusesOnlyCompleteRangesWithCompatibleSeeksAndEvictsOldAudio() {
        val cache = PcmWindowCache(60_000)
        fun block(start:Long) = PcmWindow(start,FloatArray(30_000*16) { it.toFloat() })
        val a = block(0)
        cache.put(0,a)
        assertSame(a,cache.find(0,30_000))
        assertNull(cache.find(1_000,2_000))
        assertNull(cache.find(1_000,2_000,999_999L))
        assertNull(cache.find(10_000,40_000,0))
        val sub = cache.find(1_000,2_000,0)!!
        assertEquals(1000L,sub.baseMs)
        assertArrayEquals(a.samples.copyOfRange(16_000,32_000),sub.samples,0f)
        cache.put(29_997_000,block(30_000))
        assertEquals(960_000,cache.retainedSamples)
        cache.put(59_997_000,block(60_000))
        assertNull(cache.find(0,30_000))
        assertNotNull(cache.find(30_000,60_000))
        assertEquals(960_000,cache.retainedSamples)
    }

    @Test fun suffixKeepsOriginalSeekIdentityAndOnlyFiveSecondsOfPcm() {
        val windows = PcmWindowCache(5000)
        val pcm = PcmWindow(0,FloatArray(15_000*16) { it.toFloat() })
        windows.put(0,pcm)
        assertEquals(80_000,windows.retainedSamples)
        assertNull(windows.find(10000,15000))
        assertNull(windows.find(10000,15000,5015487))
        val suffix = windows.find(10000,15000,0)!!
        assertEquals(10000L,suffix.baseMs)
        assertArrayEquals(pcm.samples.copyOfRange(160000,240000),suffix.samples,0f)
        assertNull(windows.find(9000,11000,0))
    }
}

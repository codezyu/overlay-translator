package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceBalanceTest {
    private fun sample(amplitude:Int):ByteArray {
        val data = ByteBuffer.allocate(44+44100).order(ByteOrder.LITTLE_ENDIAN)
        data.putInt(0,0x46464952).putInt(8,0x45564157).putInt(12,0x20746d66).putInt(16,16)
            .putInt(20,0x10001).putInt(24,44100).putShort(34,16).putInt(36,0x61746164).putInt(40,44100)
        for (i in 4454 until data.capacity() step 2) data.putShort(i,amplitude.toShort())
        return data.array()
    }
    @Test fun levelsMatchWithoutBoostingSilence() {
        assertArrayEquals(sample(3000),balanceVoice(sample(1600)))
        assertArrayEquals(sample(3000),balanceVoice(sample(5800)))
        assertArrayEquals(sample(0),balanceVoice(sample(0)))
        assertArrayEquals(byteArrayOf(1),balanceVoice(byteArrayOf(1)))
    }
    @Test fun limitsChasingAndRespectsUserRate() {
        val q = SpeechQueue(longArrayOf(0,500,500,1000),0,0)
        q.prepare(0,Reading(speed=1.15),listOf(VoiceTiming(3200,2000,500)))
        assertEquals(1.12f,q.speed(3200,1.0,6000),0.001f)
        assertEquals(1.5f,SpeechQueue(longArrayOf(0,2000),0,0).apply { prepare(0,Reading(),listOf(VoiceTiming(2000,2000,2000))) }.speed(2000,1.5),0.001f)
        assertEquals(0.90,VoiceTiming(1300,2000).natural,0.001)
        assertEquals(0,voicePaceMs("好的。"))
        assertEquals(0,voicePaceMs("Player Piano"))
        assertTrue(voicePaceMs("我们今天聊聊这个话题。")>1500)
        q.advance()
        q.prepare(1,Reading())
        assertEquals(1.35f,q.speed(3200,1.0,6000),0.001f)
    }

    @Test fun shortLineAbsorbsOverrunAndChangesAreGradual() {
        val long = VoiceTiming(3000,3000,2000)
        val short = VoiceTiming(1000,1000,4000)
        assertEquals(1.0,batchFactor(listOf(long,short),0,0,1.0),0.0001)
        assertEquals(1.09,batchFactor(listOf(long,short.copy(rawMs=3000,expectedMs=3000)),0,0,1.0),0.0001)
        val q = SpeechQueue(longArrayOf(0,2000,2000,4000),0,0)
        q.prepare(0,Reading(),listOf(long,short))
        assertEquals(1f,q.speed(3000,1.0),0.001f)
        q.advance()
        q.prepare(1,Reading(),listOf(VoiceTiming(3000,2000,4000)))
        assertEquals(1.035f,q.speed(3000,1.0),0.001f)
    }
}

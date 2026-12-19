package app.interpreter.bili

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Zonos emits canonical 44.1 kHz mono PCM16. Keep silence and within-line dynamics. */
fun balanceVoice(wav:ByteArray):ByteArray {
    if (wav.size < 44 || wav.size%2 != 0) return wav
    val data = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    if (data.getInt(0)!=0x46464952 || data.getInt(8)!=0x45564157 ||
        data.getInt(12)!=0x20746d66 || data.getInt(16)!=16 || data.getInt(20)!=0x10001 ||
        data.getInt(24)!=44100 || data.getShort(34).toInt()!=16 ||
        data.getInt(36)!=0x61746164 || data.getInt(40)!=wav.size-44) return wav
    data.position(44)
    val samples = data.asShortBuffer()
    val count = samples.capacity()
    val frame = 2205
    val power = DoubleArray((count+frame-1)/frame) { i ->
        val start = i*frame
        val end = minOf(start+frame,count)
        var energy = 0.0
        for (j in start until end) {
            val x = samples[j].toDouble()
            energy += x*x
        }
        energy/(end-start)
    }
    val gate = maxOf(10000.0,(power.maxOrNull() ?: 0.0)*0.005)
    val active = power.filter { it >= gate }
    if (active.size < 3) return wav
    val gain = (3000.0/sqrt(active.average())).coerceIn(0.5,2.0)
    for (i in 0 until count) {
        val x = samples[i]*gain
        val y = if (abs(x) <= 25000) x else sign(x)*(25000+6000*tanh((abs(x)-25000)/6000))
        samples.put(i,y.roundToInt().toShort())
    }
    return wav
}

// Estimate reading time only for predominantly Chinese lines. Don't stretch short interjections.
fun voicePaceMs(line:String):Int {
    val chars = line.count { it in '一'..'鿿' }
    if (chars < 6 || chars*10 < line.count { it.isLetterOrDigit() }*8) return 0
    val breaks = line.trimEnd('。','！','？','，','!','?',',','.').count { it in "，。！？、；：,!?;" }
    return chars*180 + breaks*140 + 170
}

data class VoiceTiming(val rawMs:Int, val expectedMs:Int, val endMs:Long = 0, val pause:Int = 0) {
    val natural:Double get() = if (expectedMs > 0 && rawMs > 0)
        (rawMs.toDouble()/expectedMs).coerceIn(0.90,1.10) else 1.0
}

// Replan at sentence boundaries. The next short line can absorb an overrun,
// but a long pause outside this group cannot be borrowed for catch-up.
fun batchFactor(lines:List<VoiceTiming>,start:Long,lag:Long,tone:Double):Double {
    val span = (lines.last().endMs-start).coerceAtLeast(1)
    val spoken = lines.sumOf { it.rawMs/it.natural }
    val pauses = lines.dropLast(1).sumOf { it.pause.coerceIn(0,250) }
    val debt = (lag-400).coerceIn(0L,1800L)
    val pressure = ((spoken+pauses+debt)/span-1).coerceIn(0.0,0.09)
    val correction = if (lines.size > 1) pressure else (debt/30000.0).coerceAtMost(0.06)
    return (lines.first().natural*tone.coerceIn(0.97,1.03)*(1+correction)).coerceIn(0.90,1.12)
}

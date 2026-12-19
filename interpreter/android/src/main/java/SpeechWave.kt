package app.interpreter.bili

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

// Accept PCM16 mono, including WAV files with extra RIFF chunks.
// Preserve unknown formats and ancillary chunks byte for byte.
fun editMonoWave(wav:ByteArray, edit:(ShortArray,Int)->ShortArray):ByteArray {
    if (wav.size < 44) return wav
    val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    if (b.getInt(0)!=0x46464952 || b.getInt(8)!=0x45564157) return wav
    var i = 12
    var rate = 0
    while (i <= wav.size-8) {
        val len = b.getInt(i+4)
        val pos = i+8
        if (len !in 0..wav.size-pos) return wav
        when (b.getInt(i)) {
            0x20746d66 -> {
                if (len<16 || b.getInt(pos)!=0x10001 || b.getShort(pos+14).toInt()!=16) return wav
                rate = b.getInt(pos+4)
            }
            0x61746164 -> {
                if (rate !in 8000..96000 || len%2!=0 || len==0) return wav
                b.position(pos)
                val pcm = ShortArray(len/2)
                b.asShortBuffer().get(pcm)
                val result = edit(pcm,rate)
                require(result.size in 1..pcm.size)
                b.asShortBuffer().put(result)
                val removed = len-result.size*2
                if (removed==0) return wav
                wav.copyInto(wav,pos+len-removed,pos+len)
                b.putInt(i+4,len-removed)
                b.putInt(4,wav.size-removed-8)
                return wav.copyOf(wav.size-removed)
            }
        }
        i = pos+len+len%2
    }
    return wav
}

fun trimQuietEdges(pcm:ShortArray,rate:Int):ShortArray {
    val peak = pcm.maxOfOrNull { abs(it.toInt()) } ?: return pcm
    val limit = maxOf(16,peak/100)
    val first = pcm.indexOfFirst { abs(it.toInt())>limit }
    if (first < 0) return pcm
    val last = pcm.indexOfLast { abs(it.toInt())>limit }
    val start = (first-rate*75/1000).coerceAtLeast(0)
    val end = (last+1+rate*100/1000).coerceAtMost(pcm.size)
    return if (start==0 && end==pcm.size) pcm else pcm.copyOfRange(start,end)
}

object SpeechOutput {
    fun prepare(file:File, measured:(Int)->Unit = {}):Boolean {
        if (!file.isFile) return false
        if (file.length() !in 44..24_000_000L) return true
        val bytes = editMonoWave(file.readBytes()) { pcm,rate ->
            trimQuietEdges(pcm,rate).also {
                balancePcm(it,rate)
                measured((it.size*1000L/rate).toInt())
            }
        }
        file.writeBytes(bytes)
        return true
    }
}

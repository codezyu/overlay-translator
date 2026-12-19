package app.interpreter.bili

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class CloudSpeechError(message: String, val suspendService: Boolean = false) : Exception(message)

private fun invalid(): Nothing = throw CloudSpeechError("未收到完整的语音，请检查服务和音色")
private fun ByteArray.tag(pos: Int) = String(this,pos,4,Charsets.US_ASCII)

fun decodeAudio64(value: String): ByteArray = try {
    Base64.getDecoder().decode(value.substringAfter("base64,").replace("\n","").replace("\r","").trim())
} catch (_: IllegalArgumentException) { invalid() }

// All four adapters produce mono PCM16 in a canonical RIFF container for
// MediaPlayer and DubbingAudioCache. Preserve the provider's sample rate.
class CloudPcm private constructor(val rate: Int, val samples: ByteArray) {
    companion object {
        fun parse(bytes: ByteArray, rawRate: Int? = null): CloudPcm {
            if (bytes.size < 32) invalid()
            if (bytes.tag(0) != "RIFF") {
                if (rawRate == null || bytes.size % 2 != 0 || bytes.tag(0).startsWith("ID3") ||
                    bytes.tag(0) == "OggS" || bytes.tag(0) == "fLaC") invalid()
                return CloudPcm(rawRate, bytes)
            }
            if (bytes.tag(8) != "WAVE") invalid()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val size = b.getInt(4)
            if (size != -1 && size > bytes.size-8) invalid()
            var format = 0
            var bits = 0
            var rate = 0
            var i = 12
            while (i <= bytes.size-8) {
                val chunk = bytes.tag(i)
                val start = i+8
                val n = b.getInt(i+4).let { if (it == -1 && chunk == "data") bytes.size-start else it }
                if (n < 0 || n > bytes.size-start) invalid()
                if (chunk == "fmt " && n >= 16) {
                    format = b.getShort(start).toInt()
                    if (b.getShort(start+2).toInt() != 1) invalid()
                    rate = b.getInt(start+4)
                    bits = b.getShort(start+14).toInt()
                }
                if (chunk == "data") {
                    if (n < 32 || rate !in 8000..96000 || n % 2 != 0) invalid()
                    if (format == 1 && bits == 16) return CloudPcm(rate,bytes.copyOfRange(start,start+n))
                    if (format == 3 && bits == 32 && n%4 == 0) {
                        val pcm = ByteBuffer.allocate(n/2).order(ByteOrder.LITTLE_ENDIAN)
                        repeat(n/4) { j ->
                            val v = b.getFloat(start+j*4)
                            if (!v.isFinite()) invalid()
                            pcm.putShort((v*32768).toInt().coerceIn(-32768,32767).toShort())
                        }
                        return CloudPcm(rate,pcm.array())
                    }
                    invalid()
                }
                i = start + n + n%2
            }
            invalid()
        }

        fun wav(parts: List<CloudPcm>): ByteArray {
            val rate = parts.firstOrNull()?.rate ?: invalid()
            val n = parts.sumOf { it.samples.size }
            if (parts.any { it.rate != rate } || n !in 32..MAX_AUDIO_BYTES) invalid()
            val b = ByteBuffer.allocate(44+n).order(ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt(36+n).put("WAVEfmt ".toByteArray())
            b.putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
            b.put("data".toByteArray()).putInt(n)
            for (part in parts) b.put(part.samples)
            return b.array()
        }
    }
}

const val MAX_AUDIO_BYTES = 16*1024*1024

// Keep provider limits independent of subtitle segmentation and never split a surrogate pair.
fun cloudChunks(text: String, limit: Int): List<String> {
    require(limit > 1)
    val out = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(text.length,start+limit)
        if (end < text.length) {
            val stop = (end-1 downTo start+limit/2).firstOrNull { text[it] in "。！？；，、!?;,. \n" }
            if (stop != null) end = stop+1
            if (text[end-1].isHighSurrogate()) end--
        }
        val part = text.substring(start,end).trim()
        if (part.isNotEmpty()) out.add(part)
        start = end
    }
    return out
}

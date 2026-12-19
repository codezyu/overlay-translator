package app.interpreter.bili

import java.nio.ShortBuffer

/**
 * Reads PCM16 directly from a codec buffer. Keep one mixed sample across packets
 * for interpolation, not a second, potentially multi-megabyte source-rate array.
 * Position and interpolation deliberately match the original whole-window calculation.
 */
internal class PcmResampler(private val startMs: Long, endMs: Long) {
    private val out = FloatArray(((endMs-startMs)*16).toInt())
    private val stopUs = endMs*1000L + 50_000L
    private var originMs = 0.0
    private var consumed = 0L
    private var written = 0
    private var last = 0f

    fun accept(samples: ShortBuffer, timeUs: Long, frames: Int, hz: Int, channels: Int): Boolean {
        if (timeUs > stopUs) return true
        // Original samples are timestamped at timeUs + floor(frame * 1e6 / hz).
        val first = if (timeUs >= 0) 0 else ((-timeUs * hz + 999_999) / 1_000_000).coerceAtMost(frames.toLong()).toInt()
        val limit = (((stopUs-timeUs+1)*hz+999_999) / 1_000_000).coerceAtMost(frames.toLong()).toInt()
        if (first >= limit) return limit < frames
        if (consumed == 0L) originMs = (timeUs + first*1_000_000L/hz) / 1000.0
        val end = consumed + (limit-first)
        while (written < out.size) {
            val target = startMs + written/16.0
            val pos = (target-originMs)*hz/1000.0
            val i = kotlin.math.floor(pos).toLong()
            if (i < 0) {
                written++
                continue
            }
            if (i+1 >= end) break
            val frame = (i-consumed).toInt()+first
            val a = if (i < consumed) last else mix(samples,frame*channels,channels)
            val b = mix(samples,(frame+1)*channels,channels)
            val fraction = (pos-i).toFloat()
            out[written++] = a*(1f-fraction) + b*fraction
        }
        last = mix(samples,(limit-1)*channels,channels)
        consumed = end
        return limit < frames || written == out.size
    }

    fun finish(hz: Int): PcmWindow {
        if (consumed == 0L) return PcmWindow(startMs,FloatArray(0))
        while (written < out.size) {
            val pos = (startMs+written/16.0-originMs)*hz/1000.0
            if (kotlin.math.floor(pos).toLong() != consumed-1) break
            out[written++] = last
        }
        return PcmWindow(startMs,out)
    }

    private fun mix(input: ShortBuffer, off: Int, count: Int): Float = when (count) {
        1 -> input.get(off)/32768f
        2 -> (input.get(off).toInt()+input.get(off+1).toInt())/65536f
        else -> {
            var sum = 0
            for (c in 0 until count) sum += input.get(off+c).toInt()
            sum/(32768f*count)
        }
    }
}

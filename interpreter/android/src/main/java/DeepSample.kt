package app.interpreter.bili

import kotlin.math.log10
import kotlin.math.sqrt

data class DeepSample(val pcm:FloatArray,val start:Long,val quality:Double)

// Speech-only intervals come from the diarizer. Envelope contrast is a proxy
// for a quiet background, not a music detector.
internal fun sampleQuality(x:FloatArray):Double {
    val rms = (0 until x.size/800).map { frame ->
        var sum = 0.0
        for (i in frame*800 until (frame+1)*800) sum += x[i]*x[i]
        sqrt(sum/800)
    }.sorted()
    if (rms.size < 40) return 0.0
    val high = rms[rms.size*8/10]
    if (high < .012 || x.count { kotlin.math.abs(it) >= .998 } > x.size/500) return 0.0
    val active = rms.count { it > maxOf(.009,high*.12) }.toDouble()/rms.size
    val contrast = 20*log10(high/rms[rms.size/10].coerceAtLeast(.002))
    if (active < .55 || contrast < 5) return 0.0
    return 4.0*(x.size/16000.0).coerceAtMost(8.0) + contrast.coerceAtMost(24.0) + 12*active
}

fun deepSamples(pcm:PcmWindow, turns:List<Turn>):List<DeepSample> {
    val result = mutableListOf<DeepSample>()
    for (turn in turns) {
        val begin = maxOf(20000L,turn.startMs)
        if (turn.endMs-begin < 4500) continue
        val last = maxOf(begin,turn.endMs-8000)
        for (start in listOf(begin,(begin+last)/2,last).distinct()) {
            val from = ((start-pcm.baseMs)*16).toInt()
            val to = ((minOf(start+8000,turn.endMs)-pcm.baseMs)*16).toInt()
            if (from < 0 || to > pcm.samples.size || to <= from) continue
            val x = cleanVoiceSample(pcm.samples.copyOfRange(from,to)) ?: continue
            if (x.size < 72000) continue
            val score = sampleQuality(x)
            if (score >= 36.0) result.add(DeepSample(x,start,score))
        }
    }
    return result
}

fun referencePcm(raw:ByteArray):FloatArray {
    require(raw.size >= 46)
    val data = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    data.position(44)
    return FloatArray((raw.size-44)/2) { data.short/32768f }
}

fun beatsReference(best:DeepSample,raw:ByteArray):Boolean {
    if (raw.size < 46) return false
    val original = referencePcm(raw)
    if (best.pcm.size < original.size*.85) return false
    return best.quality >= sampleQuality(original)+5.0
}

// The envelope heuristic has 68 possible points. Present a relative score,
// not a probability of matching a particular speaker.
fun qualityPoints(score:Double) = kotlin.math.round(score*100/68).toInt().coerceIn(0,100)

fun canImprove(best:DeepSample, current:PersonalVoice?, inUse:Boolean):Boolean {
    if (current == null) return true
    if (current.favorite || inUse || best.pcm.size < current.seconds*16000*.85) return false
    return current.quality?.let { best.quality >= it+5.0 } ?: true
}

fun selectionUses(id:String, entries:Map<String,*>):Boolean = entries.any { (key,value) ->
    value is String && when {
        key == "engine" -> value == localEngine(id)
        key.startsWith("cast-voice-") -> value.substringBefore(':') == id
        key.startsWith("roles-v1-") -> value.contains(id)
        else -> false
    }
}

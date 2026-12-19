package app.interpreter.bili

import kotlin.math.*

// Only sustained differences affect local gain. Silence is excluded from
// the estimate, and interpolation keeps the gain continuous at frame edges.
fun balancePcm(samples:ShortArray,rate:Int) {
    val step = rate/40
    val power = DoubleArray((samples.size+step-1)/step) { i ->
        val start = i*step
        val end = minOf(start+step,samples.size)
        var sum = 0.0
        for (j in start until end) sum += samples[j].toDouble()*samples[j]
        sum/(end-start)
    }
    val peak = power.maxOrNull() ?: return
    val gate = max(3600.0,peak*.0025)
    val active = power.filter { it >= gate }
    if (active.size < 5 || peak < 22500) return
    val mean = active.average()
    val gain = DoubleArray(power.size) { i ->
        var total = 0.0
        var weight = 0
        for (j in max(0,i-6)..min(power.lastIndex,i+6)) {
            if (power[j] < gate) continue
            val w = 7-abs(i-j)
            total += power[j]*w
            weight += w
        }
        val local = if (weight >= 8) total/weight else mean
        (mean/local).pow(.34).coerceIn(.55,1.85)
    }
    val adjusted = power.indices.sumOf { if (power[it] >= gate) power[it]*gain[it]*gain[it] else 0.0 }
    val scale = (3000.0/sqrt(adjusted/active.size)).coerceIn(.20,10.0)
    for (i in samples.indices) {
        val t = max(0.0,i.toDouble()/step-.5)
        val j = t.toInt()
        val local = gain[j]+(gain[min(j+1,gain.lastIndex)]-gain[j])*(t-j)
        val x = samples[i]*(local*scale).coerceAtMost(12.0)
        val y = if (abs(x)<=25000) x else sign(x)*(25000+6000*tanh((abs(x)-25000)/6000))
        samples[i] = y.roundToInt().toShort()
    }
}

fun balanceVoice(wav:ByteArray):ByteArray = editMonoWave(wav) { pcm,rate ->
    balancePcm(pcm,rate)
    pcm
}

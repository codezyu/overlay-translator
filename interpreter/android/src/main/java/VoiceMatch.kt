package app.interpreter.bili

import kotlin.math.sqrt

// Estimate a speaking register, not a person's identity. Avoid the overlapping
// range and require consistent evidence from several parts of an utterance.
fun voiceRegister(pcm: FloatArray, rate: Int): VoiceType? {
    if (rate < 8000 || pcm.size < rate * 3/4) return null
    val stride = rate / 8000
    val hz = rate / stride
    val frame = hz / 20
    val x = DoubleArray(frame)
    val votes = mutableListOf<Double>()
    for (start in 0..minOf(pcm.size-rate/20,rate*6) step (rate/30)) {
        var mean = 0.0
        for (i in x.indices) {
            x[i] = pcm[start+i*stride].toDouble()
            mean += x[i]
        }
        mean /= frame
        var energy = 0.0
        for (i in x.indices) { x[i] -= mean; energy += x[i]*x[i] }
        if (energy < frame*0.00004) continue
        var best = 0.0
        var period = 0
        for (lag in hz/320..hz/72) {
            var cross = 0.0
            var a = 0.0
            var b = 0.0
            for (i in lag until frame) {
                val l = x[i]
                val r = x[i-lag]
                cross += l*r
                a += l*l
                b += r*r
            }
            val score = cross / sqrt(a*b + 1e-16)
            if (score > best) { best = score; period = lag }
            if (best > 0.67 && score < best-0.09) break
        }
        if (best >= 0.67) votes += hz.toDouble()/period
    }
    if (votes.size < 16) return null
    return when {
        votes.count { it < 156 } >= votes.size*0.72 -> VoiceType.M
        votes.count { it > 183 } >= votes.size*0.72 -> VoiceType.F
        else -> null
    }
}

// Track a role, not the latest frame. Ignore ambiguous cluster-to-role associations.
class VoiceLocks {
    val types = mutableMapOf<Int,VoiceType>()
    val assigned = mutableMapOf<Int,RoleVoice>()
    fun observe(mapping: Map<Int,List<Int>>, registers: Map<Int,VoiceType>) {
        for ((id,votes) in mapping) {
            if (id in types || votes.isEmpty()) continue
            val best = votes.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: continue
            if (best.value*3 < votes.size*2) continue
            val type = registers[best.key] ?: continue
            types[id] = type
            assigned.remove(id)
        }
    }
}

fun matchingVoices(packs: List<VoicePack>, preferred: RoleVoice?, type: VoiceType): List<RoleVoice> =
    packs.filter { (it.recommended || it.personalType != null) && it.voiceType() == type }
        .flatMap { pack ->
            if (pack.voices.isEmpty()) listOf(RoleVoice(pack.id,pack.defaultSid()))
            else pack.voices.map { RoleVoice(pack.id,it.sid) }
        }.sortedByDescending { it == preferred }

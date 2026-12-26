package app.interpreter.bili

// Only Mandarin personal voices use this path. The engine's short-text
// alignment inserts a pause and a reference sentence, then stops at the pause.
// A forced start disables that mechanism, so reserve it for longer replies.
internal enum class PersonalSpeech {
    STANDARD, SINGLE, SHORT, REPLY;

    val aligned get() = this != STANDARD
    val direct get() = this == REPLY

    companion object {
        // Up to four syllables may need the engine's reference sentence.
        // Bound extra alignment work to brief replies (about 2–3 s of speech).
        fun forText(text: String?): PersonalSpeech {
            if (text.isNullOrBlank()) return STANDARD
            var count = 0
            for (ch in text) {
                if (ch in '一'..'鿿') {
                    if (++count > 12) return STANDARD
                } else if (!ch.isWhitespace() && ch !in "，。、！？：；…—,.!?:;“”‘’「」『』（）()\"") {
                    return STANDARD
                }
            }
            return when (count) {
                0 -> STANDARD
                1 -> SINGLE
                in 2..4 -> SHORT
                else -> REPLY
            }
        }
    }

    // Process the generated WAV once, before caching, on the synthesis worker.
    fun finish(wav: ByteArray): ByteArray {
        if (!aligned) return wav
        return editMonoWave(wav) { samples, rate ->
            val pcm = if (this == SINGLE) singleSyllable(samples, rate) else samples
            // A direct start can begin mid-waveform. Keep consonants intact.
            val fade = minOf(pcm.size / 2, rate * 4 / 1000)
            for (i in 0 until fade) {
                val end = pcm.lastIndex - i
                pcm[i] = (pcm[i].toInt() * i / fade).toShort()
                pcm[end] = (pcm[end].toInt() * i / fade).toShort()
            }
            pcm
        }
    }
}

internal fun localSpeechKey(pack: VoicePack, sid: Int, text: String): String {
    val aligned = pack.kind == VoicePackKind.ZONOS && PersonalSpeech.forText(text).aligned
    val version = when {
        pack.id == "melo-zh-en" && text.any { it in 'a'..'z' } -> "melo-mixed-1"
        aligned -> "zonos-cmn-1"
        pack.kind == VoicePackKind.ZONOS && text.zipWithNext().any { (a,b) -> a in 'A'..'Z' && b in 'A'..'Z' } -> "zonos-ipa-1"
        else -> "sherpa-1.13.8"
    }
    return "$version|${pack.id}|${pack.files}|$sid|$text"
}

// An isolated Han syllable should have just one voiced part. An alignment
// overrun can add a second one after a pause. Require sustained speech on
// both sides of a quiet valley. A long uninterrupted vowel is kept in full.
internal fun singleSyllable(samples: ShortArray, rate: Int): ShortArray {
    val step = rate / 50 // 20 ms
    if (step < 1 || samples.size < 15 * step) return samples
    val power = DoubleArray(samples.size / step) { frame ->
        val start = frame * step
        var sum = 0L
        for (i in start until start + step) sum += samples[i].toLong() * samples[i]
        sum.toDouble() / step
    }
    val peak = power.maxOrNull() ?: return samples
    if (peak < 100.0 * 100.0) return samples
    val voiced = peak / 40 // -16 dB
    val quiet = peak / 250 // -24 dB
    var voiceFrames = 0
    var quietFrames = 0
    var boundary = 0
    var resumed = 0
    for ((i, energy) in power.withIndex()) {
        if (boundary > 0) {
            resumed = if (energy >= voiced) resumed + 1 else 0
            if (resumed >= 3) return samples.copyOf(boundary)
        } else {
            if (voiceFrames < 4) voiceFrames = if (energy >= voiced) voiceFrames + 1 else 0
            quietFrames = if (energy < quiet) quietFrames + 1 else 0
            if (voiceFrames >= 4 && quietFrames >= 5) boundary = (i + 1) * step
        }
    }
    return samples
}

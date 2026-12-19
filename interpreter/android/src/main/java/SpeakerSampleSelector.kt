package app.interpreter.bili

internal class WindowResult(val pcm: PcmWindow, val speakers: List<WindowSpeaker>, val registers: Map<Int,VoiceType>, val references: Map<Int,FloatArray>, val deep:Map<Int,List<DeepSample>>)

internal object SpeakerSampleSelector {
    fun collect(pcm:PcmWindow,speakers:List<WindowSpeaker>,extract:Boolean,enhance:Boolean,
                cancelled:()->Boolean):WindowResult {
        val detected = speakers.mapNotNull { speaker ->
            if (cancelled()) throw TaskCancelled()
            val range = speaker.sampleRange ?: return@mapNotNull null
            val sample = slicePcm(pcm,range[0],range[1]) ?: return@mapNotNull null
            val type = voiceRegister(sample,pcm.sampleRate) ?: return@mapNotNull null
            speaker.localId to type
        }.toMap()
        val refs = if (extract) speakers.mapNotNull { speaker ->
            val parts = speaker.segments.mapNotNull {
                slicePcm(pcm,it.startMs,minOf(it.endMs,it.startMs+6000))
            }
            referenceSample(parts)?.let { speaker.localId to it }
        }.toMap() else emptyMap()
        val deep = if (extract && enhance)
            speakers.associate { it.localId to deepSamples(pcm,it.segments) } else emptyMap()
        return WindowResult(pcm,speakers,detected,refs,deep)
    }
}

internal fun slicePcm(pcm: PcmWindow, startMs: Long, endMs: Long): FloatArray? {
    val rate = pcm.sampleRate
    val from = ((startMs - pcm.baseMs) * rate / 1000).toInt()
    val to = ((endMs - pcm.baseMs) * rate / 1000).toInt()
    if (from < 0 || to > pcm.samples.size || to <= from) return null
    return pcm.samples.copyOfRange(from, to)
}

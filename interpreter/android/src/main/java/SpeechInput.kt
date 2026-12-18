package app.interpreter.bili

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import java.io.Closeable
import java.io.File

object AsrModels {
    private const val base = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
    val vad = SpeakerModel("silero-vad", "Silero VAD", "", base+"silero_vad.onnx",
        643854L, false, listOf("silero_vad.onnx"), false)
    val sense = SpeakerModel("asr-sense", "SenseVoice", "",
        base+"sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2",
        163002883L, true, listOf("model.int8.onnx","tokens.txt"), false)
    val whisper = SpeakerModel("asr-whisper", "Whisper Tiny", "",
        base+"sherpa-onnx-whisper-tiny.tar.bz2", 116204861L, true,
        listOf("tiny-encoder.int8.onnx","tiny-decoder.int8.onnx","tiny-tokens.txt"), false)
    val all = listOf(vad,sense,whisper)
}

data class Cue(val start: Long, val end: Long, val text: String, val reading: Reading = Reading(), val spoken: String = text)

fun interface AsrProvider { fun recognize(samples: FloatArray): String }

class SpeechInput(context: Context, private val mode: Recognition, api: DubbingApi) : Closeable {
    private val store = SpeakerModelStore(context)
    private fun installed(model: SpeakerModel): File =
        store.installedDir(model) ?: error("请先下载 ${model.title}")
    private val vadFile = installed(AsrModels.vad).resolve("silero_vad.onnx")
    private val local: OfflineRecognizer? = when (mode) {
        Recognition.SENSE -> {
            val dir = installed(AsrModels.sense)
            OfflineModelConfig(tokens = "$dir/tokens.txt", numThreads = 2,
                senseVoice = OfflineSenseVoiceModelConfig(model = "$dir/model.int8.onnx", language = "auto"))
        }
        Recognition.WHISPER -> {
            val dir = installed(AsrModels.whisper)
            OfflineModelConfig(tokens = "$dir/tiny-tokens.txt", numThreads = 2,
                whisper = OfflineWhisperModelConfig("$dir/tiny-encoder.int8.onnx",
                    "$dir/tiny-decoder.int8.onnx", language = ""))
        }
        Recognition.CLOUD -> null
        Recognition.OFF -> error("当前没有字幕，请先开启语音识别")
    }?.let { OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = it)) }

    private val provider = if (local == null) AsrProvider(api::recognize) else AsrProvider { samples ->
        val stream = local.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            local.decode(stream)
            local.getResult(stream).text
        } finally { stream.release() }
    }

    fun recognizeClip(pcm: PcmWindow): String {
        check(local != null && pcm.samples.isNotEmpty())
        return provider.recognize(pcm.samples).trim()
    }

    fun scan(pcm: PcmWindow, cancelled: () -> Boolean, transcribe: (Long, Long, () -> String) -> String): List<Cue> {
        check(pcm.samples.isNotEmpty()) { "音轨解码为空" }
        val vad = Vad(config = VadModelConfig(sileroVadModelConfig =
            SileroVadModelConfig(model = vadFile.path, minSilenceDuration = 0.38f, maxSpeechDuration = 9f)))
        val result = mutableListOf<Cue>()
        fun drain() {
            while (!vad.empty()) {
                if (cancelled()) throw TaskCancelled()
                val segment = vad.front()
                vad.pop()
                val start = pcm.baseMs + segment.start / 16
                val end = pcm.baseMs + (segment.start + segment.samples.size).coerceAtMost(pcm.samples.size) / 16
                if (end <= start) continue
                val text = transcribe(start, end) { provider.recognize(segment.samples).trim() }
                check(text.isNotBlank()) { "未识别出人声文字，请重试或切换模型" }
                result.add(Cue(start,end,text))
            }
        }
        try {
            val frame = FloatArray(512)
            for (offset in pcm.samples.indices step 512) {
                if (cancelled()) throw TaskCancelled()
                frame.fill(0f)
                pcm.samples.copyInto(frame,0,offset,minOf(offset+512,pcm.samples.size))
                vad.acceptWaveform(frame)
                drain()
            }
            vad.flush()
            drain()
            return result
        } finally { vad.release() }
    }

    override fun close() { local?.release() }
}

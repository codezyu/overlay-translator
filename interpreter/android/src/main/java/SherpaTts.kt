package app.interpreter.bili

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File

// 本地 ONNX 语音：直接用 sherpa-onnx OfflineTts。同一实例每句传不同 sid 即可换说话人。
// 合成是同步阻塞的，只允许在 Narrator 的单线程 worker 上调用；close 也排在同一队列里。
class SherpaTts(private val pack: VoicePack, dir: File) {
    private val tts: OfflineTts?
    val speakers: Int

    init {
        tts = if (pack.kind == VoicePackKind.ZONOS) null else open(dir)
        speakers = tts?.numSpeakers() ?: 1
    }

    private fun open(dir: File): OfflineTts {
        val rules = listOf(
            "phone.fst", "date.fst", "number.fst", "new_heteronym.fst",
            "phone-zh.fst", "date-zh.fst", "number-zh.fst",
        )
            .map { File(dir, it) }
            .filter { it.isFile }
            .joinToString(",") { it.absolutePath }
        val model = when (pack.kind) {
            VoicePackKind.ZONOS -> error("非 ONNX 引擎")
            VoicePackKind.MATCHA -> OfflineTtsModelConfig(
                matcha = OfflineTtsMatchaModelConfig(
                    acousticModel = File(dir, "model-steps-3.onnx").absolutePath,
                    vocoder = File(dir, requireNotNull(pack.vocoder)).absolutePath,
                    dataDir = pack.phonemeData?.let { File(dir,it).absolutePath }.orEmpty(),
                    lexicon = File(dir, "lexicon.txt").absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                ),
                numThreads = 2,
            )
            VoicePackKind.VITS -> OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = File(dir, pack.vitsFile).absolutePath,
                    lexicon = (if (pack.id=="melo-zh-en") runCatching { MeloLexicon.file(dir) }
                        .getOrElse { File(dir,"lexicon.txt") } else File(dir,"lexicon.txt")).absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                ),
                numThreads = 2,
            )
            VoicePackKind.KOKORO -> {
                val modelFile = listOf("model.int8.onnx", "model.onnx")
                    .map { File(dir, it) }
                    .firstOrNull { it.isFile }
                    ?: File(dir, "model.onnx")
                val lexicons = listOf("lexicon-us-en.txt", "lexicon-gb-en.txt", "lexicon-zh.txt")
                    .map { File(dir, it) }
                    .filter { it.isFile }
                    .joinToString(",") { it.absolutePath }
                OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = modelFile.absolutePath,
                        voices = File(dir, "voices.bin").absolutePath,
                        tokens = File(dir, "tokens.txt").absolutePath,
                        dataDir = File(dir, "espeak-ng-data").absolutePath,
                        lexicon = lexicons,
                    ),
                    numThreads = 2,
                )
            }
        }
        val config = OfflineTtsConfig(
            model = model,
            ruleFsts = rules,
            maxNumSentences = 1,
            // sherpa-onnx 要求 silence_scale 在 [0.01, 10]；0 会被 Validate 拒绝，
            // 报 "failed to create native OfflineTts"。取最小值以减少句尾静音。
            silenceScale = 0.01f,
        )
        return OfflineTts(null, config)
    }

    // 生成一行配音并写成 WAV（MediaPlayer 直接可播）。语速由 Narrator 播放端统一调整。
    fun synthesize(text: String, sid: Int, out: File, active: () -> Boolean = { true }): Boolean {
        if (!active()) return false
        if (tts == null) {
            PersonalVoices.render(pack.id,text,out,active = active)
            return true
        }
        val audio = tts.generate(text, sid, 1.0f)
        if (audio.samples.isEmpty()) return false
        audio.save(out.absolutePath)
        return out.isFile && out.length() > 44
    }

    fun close() {
        runCatching { tts?.release() }
    }
}

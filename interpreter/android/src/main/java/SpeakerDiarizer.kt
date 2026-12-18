package app.interpreter.bili

import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.roundToLong

// 用 sherpa-onnx 的 pyannote 分段模型 + 3D-Speaker CAM++ 声纹模型区分说话人。
// 只允许在分析线程上创建、调用和关闭。同一实例跨窗口复用，避免反复加载模型。
class SpeakerDiarizer(paths: SpeakerModelPaths, private val numThreads: Int = 2) {
    private val embeddingModel: File = paths.embedding
    private val diarizer: OfflineSpeakerDiarization
    private var extractor: SpeakerEmbeddingExtractor? = null
    private val diarizerRate: Int

    init {
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = paths.segmentation.absolutePath),
                numThreads = numThreads,
            ),
            embedding = SpeakerEmbeddingExtractorConfig(
                model = paths.embedding.absolutePath,
                numThreads = numThreads,
            ),
            clustering = FastClusteringConfig(
                numClusters = -1,
                threshold = CLUSTER_THRESHOLD,
                computeConfidence = true,
            ),
            minDurationOn = 0.2f,
            minDurationOff = 0.5f,
        )
        diarizer = OfflineSpeakerDiarization(assetManager = null, config = config)
        val rate = diarizer.sampleRate()
        diarizerRate = if (rate > 0) rate else 16_000
    }

    // pcm 为 16 kHz 单声道窗口原声，baseMs 为 pcm[0] 对应的视频时间。
    // 返回的局部说话人片段已剔除多人同时发言并裁到 [retainedStartMs, retainedEndMs)。
    fun analyze(
        pcm: FloatArray,
        baseMs: Long,
        retainedStartMs: Long,
        retainedEndMs: Long,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): List<WindowSpeaker> {
        if (pcm.isEmpty() || retainedEndMs <= retainedStartMs) return emptyList()
        val diarizePcm = if (diarizerRate == 16_000) pcm else resampleLinear(pcm, 16_000, diarizerRate)
        val segments = diarizer.processWithCallback(diarizePcm, { processed, total, _ ->
            if (cancelled()) {
                1
            } else {
                if (total > 0) onProgress((processed * 100 / total).coerceIn(0, 100))
                0
            }
        }, 0L)
        if (cancelled()) throw TaskCancelled()
        val raw = ArrayList<Turn>(segments.size)
        for (s in segments) {
            if (s.speaker < 0) continue
            val startMs = baseMs + (s.start * 1000f).roundToLong()
            val endMs = baseMs + (s.end * 1000f).roundToLong()
            if (endMs > startMs) raw.add(Turn(startMs, endMs, s.speaker))
        }
        if (raw.isEmpty()) return emptyList()
        val cleaned = cleanTurns(raw)
        if (cleaned.isEmpty()) return emptyList()
        val clipped = ArrayList<Turn>(cleaned.size)
        for (t in cleaned) {
            if (cancelled()) throw TaskCancelled()
            val start = maxOf(t.startMs, retainedStartMs)
            val end = minOf(t.endMs, retainedEndMs)
            if (end > start) clipped.add(Turn(start, end, t.speakerId))
        }
        if (clipped.isEmpty()) return emptyList()
        val groups = clipped.groupBy { it.speakerId }.toSortedMap()
        val result = ArrayList<WindowSpeaker>(groups.size)
        for ((localId, segs) in groups) {
            val cleanMs = segs.sumOf { it.endMs - it.startMs }.toFloat()
            val longest = segs.maxByOrNull { it.endMs - it.startMs }
            val sampleRange = longest?.let { seg ->
                val end = minOf(seg.endMs, seg.startMs + SAMPLE_MAX_MS)
                if (end > seg.startMs) longArrayOf(seg.startMs, end) else null
            }
            val embedding = computeEmbedding(pcm, baseMs, segs, cancelled)
            result.add(WindowSpeaker(localId, embedding, cleanMs, segs, sampleRange))
        }
        return result
    }

    private fun computeEmbedding(
        pcm: FloatArray,
        baseMs: Long,
        segments: List<Turn>,
        cancelled: () -> Boolean,
    ): FloatArray? {
        val ex = try {
            extractor ?: SpeakerEmbeddingExtractor(
                assetManager = null,
                config = SpeakerEmbeddingExtractorConfig(model = embeddingModel.absolutePath, numThreads = numThreads),
            ).also { extractor = it }
        } catch (e: Throwable) {
            return null
        }
        var sum: FloatArray? = null
        var weight = 0.0
        for (seg in segments) {
            if (cancelled()) throw TaskCancelled()
            var chunkStart = seg.startMs
            while (chunkStart < seg.endMs) {
                val chunkEnd = minOf(seg.endMs, chunkStart + EMBED_MAX_CHUNK_MS)
                val from = ((chunkStart - baseMs) * 16_000L / 1000L).toInt().coerceIn(0, pcm.size)
                val to = ((chunkEnd - baseMs) * 16_000L / 1000L).toInt().coerceIn(from, pcm.size)
                if (to - from >= EMBED_MIN_SAMPLES) {
                    val vector = runCatching {
                        val stream = ex.createStream()
                        try {
                            stream.acceptWaveform(pcm.copyOfRange(from, to), 16_000)
                            stream.inputFinished()
                            if (ex.isReady(stream)) ex.compute(stream) else null
                        } finally {
                            runCatching { stream.release() }
                        }
                    }.getOrNull()
                    if (vector != null && vector.isNotEmpty() && vector.all { it.isFinite() }) {
                        val acc = sum ?: FloatArray(vector.size).also { sum = it }
                        if (acc.size == vector.size) {
                            val w = (chunkEnd - chunkStart).toFloat()
                            for (i in vector.indices) acc[i] += vector[i] * w
                            weight += w
                        }
                    }
                }
                chunkStart = chunkEnd
            }
        }
        val acc = sum ?: return null
        if (weight <= 0.0) return null
        var norm = 0.0
        for (x in acc) norm += x.toDouble() * x
        norm = kotlin.math.sqrt(norm)
        if (norm < 1e-6) return null
        return FloatArray(acc.size) { (acc[it] / norm).toFloat() }
    }

    fun close() {
        runCatching { extractor?.release() }
        extractor = null
        runCatching { diarizer.release() }
    }

    companion object {
        const val CLUSTER_THRESHOLD = 0.5f
        const val EMBED_MAX_CHUNK_MS = 5_000L
        const val EMBED_MIN_SAMPLES = 4_800
        const val SAMPLE_MAX_MS = 6_000L
    }
}

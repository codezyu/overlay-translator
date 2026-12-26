package app.interpreter.bili

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

enum class VoicePackKind { MATCHA, VITS, KOKORO, ZONOS }

data class VoicePackFile(val name: String, val url: String, val bytes: Long, val archive: Boolean)

data class VoicePack(
    val id: String,
    val title: String,
    val summary: String,
    val kind: VoicePackKind,
    val speakers: Int,
    val license: String,
    val files: List<VoicePackFile>,
    val required: List<String>,
    val voices: List<PackVoice> = emptyList(),
    val recommended: Boolean = false,
    val vitsFile: String = "model.onnx",
    val vocoder: String? = null,
    val phonemeData: String? = null,
    val personalType: VoiceType? = null,
) {
    val displayTitle: String get() = if (recommended) "推荐 · $title" else title
    val bytes: Long get() = files.sumOf { it.bytes }
}

// Kokoro 等带音色目录的包：按目录校验/显示真实 sid；没有目录的旧包沿用说话人序号。
fun VoicePack.defaultSid(): Int = voices.find { it.sid == 58 }?.sid ?: voices.minOfOrNull { it.sid } ?: 0

fun VoicePack.voiceLabel(sid: Int): String? =
    voices.find { it.sid == sid }?.let { "${it.groupTitle} · ${it.name}（sid ${sid}）" }

fun VoicePack.voiceGroups(): List<Pair<String, List<PackVoice>>> = listOf(
    "中文男声" to voices.filter { it.groupTitle == "中文男声" },
    "中文女声" to voices.filter { it.groupTitle == "中文女声" },
    "英文女声" to voices.filter { it.groupTitle == "英文女声" },
).filter { it.second.isNotEmpty() }.map { it.first to it.second.sortedBy { v -> v.sid } }

// 模型和 vocoder 来自 sherpa-onnx 的官方发布资产；只在用户点下载时才取。
object VoicePackCatalog {
    private const val RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    val packs: List<VoicePack> = listOf(
        VoicePack(
            id = "melo-zh-en",
            title = "MeloTTS · 中英混读女声",
            summary = "单人配音，支持中英混读和常见英文缩写，生词读音取决于词典",
            kind = VoicePackKind.VITS, speakers = 1, recommended = true,
            license = "MeloTTS · MIT",
            files = listOf(VoicePackFile("vits-melo-tts-zh_en.tar.bz2",
                "$RELEASES/tts-models/vits-melo-tts-zh_en.tar.bz2", 167218472L, true)),
            required = listOf("model.onnx", "lexicon.txt", "tokens.txt", "date.fst", "number.fst"),
        ),
        VoicePack(
            id = "matcha-zh-en",
            title = "Matcha · 中英双语",
            summary = "单人配音，支持中英文混合朗读",
            kind = VoicePackKind.MATCHA, speakers = 1, recommended = true,
            vocoder = "vocos-16khz-univ.onnx", phonemeData = "espeak-ng-data",
            license = "许可见模型发布页",
            files = listOf(
                VoicePackFile("matcha-icefall-zh-en.tar.bz2",
                    "$RELEASES/tts-models/matcha-icefall-zh-en.tar.bz2", 79033838L, true),
                VoicePackFile("vocos-16khz-univ.onnx",
                    "$RELEASES/vocoder-models/vocos-16khz-univ.onnx", 53882848L, false),
            ),
            required = listOf("model-steps-3.onnx", "vocos-16khz-univ.onnx", "lexicon.txt", "tokens.txt",
                "espeak-ng-data/phondata", "espeak-ng-data/phonindex", "espeak-ng-data/phontab"),
        ),
        VoicePack(
            id = "matcha-zh-baker",
            recommended = true, vocoder = "vocos-22khz-univ.onnx",
            title = "中文女声 · Matcha Baker",
            summary = "普通话旁白，英文使用中文读法或逐字母拼读。中英混读建议选 MeloTTS",
            kind = VoicePackKind.MATCHA,
            speakers = 1,
            license = "开源模型，许可见 sherpa-onnx 发布页",
            files = listOf(
                VoicePackFile(
                    "matcha-icefall-zh-baker.tar.bz2",
                    "$RELEASES/tts-models/matcha-icefall-zh-baker.tar.bz2",
                    75447964L, true,
                ),
                VoicePackFile(
                    "vocos-22khz-univ.onnx",
                    "$RELEASES/vocoder-models/vocos-22khz-univ.onnx",
                    53884024L, false,
                ),
            ),
            required = listOf("model-steps-3.onnx", "vocos-22khz-univ.onnx", "lexicon.txt", "tokens.txt"),
        ),
        VoicePack(
            id = "fanchen-wnj",
            title = "科技解说 · 中文男声",
            summary = "Fanchen WNJ · 单人普通话男声，16 kHz",
            kind = VoicePackKind.VITS, speakers = 1, recommended = true,
            license = "模型来源及许可见 sherpa-onnx 发布页",
            vitsFile = "vits-zh-hf-fanchen-wnj.onnx",
            files = listOf(VoicePackFile("vits-zh-hf-fanchen-wnj.tar.bz2",
                "$RELEASES/tts-models/vits-zh-hf-fanchen-wnj.tar.bz2",119159130L,true)),
            required = listOf("vits-zh-hf-fanchen-wnj.onnx","lexicon.txt","tokens.txt","date.fst","number.fst"),
        ),
        VoicePack(
            id = "vits-zh-ll",
            title = "双男声 · 中文访谈",
            summary = "低沉、清亮两种普通话男声，共用一个离线模型，16 kHz",
            kind = VoicePackKind.VITS, speakers = 5, recommended = true,
            license = "模型来源及许可见 sherpa-onnx 发布页",
            files = listOf(VoicePackFile("sherpa-onnx-vits-zh-ll.tar.bz2",
                "$RELEASES/tts-models/sherpa-onnx-vits-zh-ll.tar.bz2",118810709L,true)),
            required = listOf("model.onnx","lexicon.txt","tokens.txt","date.fst","number.fst"),
            voices = listOf(PackVoice(1,"低沉男声","zh",VoiceGender.MALE),
                PackVoice(4,"清亮男声","zh",VoiceGender.MALE)),
        ),
        VoicePack(
            id = "vits-aishell3",
            title = "多说话人 · VITS AISHELL-3",
            summary = "174 个中文说话人，体积小、合成最快，适合分角色配音",
            kind = VoicePackKind.VITS,
            speakers = 174,
            license = "开源模型，许可见 sherpa-onnx 发布页",
            files = listOf(
                VoicePackFile(
                    "vits-icefall-zh-aishell3.tar.bz2",
                    "$RELEASES/tts-models/vits-icefall-zh-aishell3.tar.bz2",
                    31559701L, true,
                ),
            ),
            required = listOf("model.onnx", "lexicon.txt", "tokens.txt"),
        ),
        VoicePack(
            id = "kokoro-v1_1",
            title = "Kokoro v1.1 · 中文男女声（未量化）",
            summary = "103 个音色：中文男声 45、中文女声 55、英文女声 3；未量化音质基准版，包体大",
            kind = VoicePackKind.KOKORO,
            speakers = 103,
            license = "开源模型，许可见 sherpa-onnx 发布页",
            files = listOf(
                VoicePackFile(
                    "kokoro-multi-lang-v1_1.tar.bz2",
                    "$RELEASES/tts-models/kokoro-multi-lang-v1_1.tar.bz2",
                    364855331L, true,
                ),
            ),
            required = listOf(
                "model.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt", "lexicon-gb-en.txt",
                "lexicon-zh.txt", "espeak-ng-data/phonindex",
            ),
            voices = KokoroV1_1.voices,
        ),
        VoicePack(
            id = "kokoro-v1_1-int8",
            title = "Kokoro v1.1 · 中文男女声（INT8）",
            summary = "同样 103 个音色；INT8 量化版体积小、速度快，音质与速度需真机试听",
            kind = VoicePackKind.KOKORO,
            speakers = 103,
            license = "开源模型，许可见 sherpa-onnx 发布页",
            files = listOf(
                VoicePackFile(
                    "kokoro-int8-multi-lang-v1_1.tar.bz2",
                    "$RELEASES/tts-models/kokoro-int8-multi-lang-v1_1.tar.bz2",
                    147052523L, true,
                ),
            ),
            required = listOf(
                "model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt", "lexicon-gb-en.txt",
                "lexicon-zh.txt", "espeak-ng-data/phonindex",
            ),
            voices = KokoroV1_1.voices,
        ),
    )

    fun byId(id: String): VoicePack? = packs.firstOrNull { it.id == id } ?: PersonalVoices.records.find { it.id==id }?.pack()
}

class VoicePackCancelled : Exception("已取消")

// 音色包存在应用私有目录 filesDir/voices/<id>/：覆盖升级会保留，卸载或清除数据才会删除。
// 不校验 SHA-256：按固定字节数检查下载完整性，并用 .ready 清单检查关键文件的大小。
class VoicePackStore(context: Context) {
    private val app = context.applicationContext
    private val voicesDir = File(app.filesDir, "voices")
    private val partsDir = File(app.cacheDir, "voice-packs")

    fun installedDir(pack: VoicePack): File? {
        if (pack.id.startsWith("personal-")) return if (PersonalVoices.available &&
            PersonalVoices.records.any { it.id == pack.id }) app.filesDir else null
        val dir = File(voicesDir, pack.id)
        val marker = File(dir, ".ready")
        if (!marker.isFile) return null
        val lines = runCatching { marker.readLines() }.getOrNull() ?: return null
        if (lines.isEmpty()) return null
        for (line in lines) {
            val tab = line.indexOf('\t')
            if (tab <= 0) return null
            val size = line.substring(tab + 1).toLongOrNull() ?: return null
            val file = File(dir, line.substring(0, tab))
            if (!file.isFile || file.length() != size) return null
        }
        return dir
    }

    fun invalidate(pack: VoicePack) {
        File(voicesDir, pack.id).deleteRecursively()
    }

    fun delete(pack: VoicePack) {
        File(voicesDir, pack.id).deleteRecursively()
        for (file in pack.files) File(partsDir, file.name).delete()
    }

    fun install(pack: VoicePack, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        voicesDir.mkdirs()
        partsDir.mkdirs()
        val total = pack.bytes
        var done = 0L
        for (file in pack.files) {
            val base = done
            download(file.url, File(partsDir, file.name), file.bytes, cancelled) { got ->
                onProgress(base + got.coerceAtMost(file.bytes), total)
            }
            done += file.bytes
        }
        val staging = File(voicesDir, ".${pack.id}.tmp")
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("无法创建音色目录")
        try {
            for (file in pack.files) {
                if (file.archive) extractTarBz2(File(partsDir, file.name), staging)
            }
            flatten(staging)
            for (file in pack.files) {
                if (!file.archive) File(partsDir, file.name).copyTo(File(staging, file.name), overwrite = true)
            }
            val entries = pack.required.map { relative ->
                val file = File(staging, relative)
                check(file.isFile && file.length() > 0) { "音色包缺少文件 $relative" }
                "$relative\t${file.length()}"
            }
            File(staging, ".ready").writeText(entries.joinToString("\n"))
            val dest = File(voicesDir, pack.id)
            dest.deleteRecursively()
            check(staging.renameTo(dest)) { "无法保存音色包" }
            for (file in pack.files) File(partsDir, file.name).delete()
            onProgress(total, total)
        } catch (error: Throwable) {
            staging.deleteRecursively()
            throw error
        }
    }

    private fun download(url: String, dest: File, expected: Long, cancelled: () -> Boolean, progress: (Long) -> Unit) {
        dest.parentFile?.mkdirs()
        var have = if (dest.isFile) dest.length() else 0L
        if (have > expected) {
            dest.delete()
            have = 0L
        }
        if (have == expected) {
            progress(have)
            return
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "overlay-translator-interpreter")
            setRequestProperty("Accept-Encoding", "identity")
            if (have > 0) setRequestProperty("Range", "bytes=$have-")
        }
        var target = expected
        try {
            val code = conn.responseCode
            if (code == 416) {
                conn.disconnect()
                dest.delete()
                return download(url, dest, expected, cancelled, progress)
            }
            val append = code == HttpURLConnection.HTTP_PARTIAL && have > 0
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("下载失败 HTTP $code")
            }
            // 以服务端返回的总长度为准：GitHub API 报的 asset size 会和 CDN 实际字节数差几十字节
            // （matcha-icefall-zh-baker API 报 75448024，实际 75447964），写死 expected 会永远判为不完整。
            val serverTotal = when (code) {
                HttpURLConnection.HTTP_PARTIAL ->
                    conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                else -> conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
            }
            if (serverTotal != null && serverTotal > 0) target = serverTotal
            if (!append) have = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest, append).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw VoicePackCancelled()
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        have += read
                        progress(have)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        if (cancelled()) throw VoicePackCancelled()
        if (dest.length() != target) {
            throw IOException("下载不完整（${dest.length()}/$target 字节），请重试")
        }
        progress(dest.length())
    }

    private fun extractTarBz2(archive: File, dest: File) {
        val root = dest.canonicalFile
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive))).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val target = File(dest, entry.name).canonicalFile
                    if (target != root && !target.path.startsWith(root.path + File.separator)) {
                        throw IOException("压缩包包含非法路径: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                        continue
                    }
                    if (!entry.isFile) continue
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> tar.copyTo(out) }
                }
            }
        }
    }

    // 模型压缩包通常把所有文件放在一个顶层目录里；摊平后直接放在音色包目录下。
    private fun flatten(dir: File) {
        val entries = dir.listFiles().orEmpty()
        if (entries.size != 1 || !entries[0].isDirectory) return
        val root = entries[0]
        for (child in root.listFiles().orEmpty()) {
            val target = File(dir, child.name)
            if (target.exists()) target.deleteRecursively()
            if (!child.renameTo(target)) {
                child.copyRecursively(target, overwrite = true)
                child.deleteRecursively()
            }
        }
        root.deleteRecursively()
    }
}

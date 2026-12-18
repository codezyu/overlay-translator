package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// 多人配音的识别模型独立于音色包：存放在 filesDir/speaker-models/，覆盖升级会保留。
// 不校验 SHA-256：下载按已知字节数 / 服务端总长度检查完整度，解压后用 .ready 清单记录并校验关键文件大小。
data class SpeakerModel(
    val id: String,
    val title: String,
    val summary: String,
    val url: String,
    val bytes: Long,
    val archive: Boolean,
    val required: List<String>,
    val anyOf: Boolean,
)

object SpeakerModelCatalog {
    private const val RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    const val SEGMENTATION_ID = "pyannote-segmentation"
    const val EMBEDDING_ID = "campplus-embedding"
    const val EMBEDDING_FILE = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx"

    val segmentation = SpeakerModel(
        id = SEGMENTATION_ID,
        title = "说话人分段模型 · Pyannote",
        summary = "切分语音区间并标出多人同时发言",
        url = "$RELEASES/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
        bytes = 6_958_444L,
        archive = true,
        required = listOf("model.int8.onnx", "model.onnx"),
        anyOf = true,
    )
    val embedding = SpeakerModel(
        id = EMBEDDING_ID,
        title = "声纹模型 · 3D-Speaker CAM++",
        summary = "提取中文和英文说话人的声纹",
        url = "$RELEASES/speaker-recongition-models/$EMBEDDING_FILE",
        bytes = 28_281_139L,
        archive = false,
        required = listOf(EMBEDDING_FILE),
        anyOf = false,
    )
    val models: List<SpeakerModel> = listOf(segmentation, embedding)
    val totalBytes: Long get() = models.sumOf { it.bytes }
}

data class SpeakerModelPaths(val segmentation: File, val embedding: File)

class SpeakerModelCancelled : Exception("已取消")

class SpeakerModelStore(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "speaker-models")
    private val partsDir = File(app.cacheDir, "speaker-model-parts")

    fun installedDir(model: SpeakerModel): File? {
        val dir = File(root, model.id)
        val marker = File(dir, ".ready")
        if (!marker.isFile) return null
        val lines = runCatching { marker.readLines() }.getOrNull() ?: return null
        val entries = lines.filter { it.isNotBlank() }
        if (entries.isEmpty()) return null
        val present = HashSet<String>()
        for (line in entries) {
            val tab = line.indexOf('\t')
            if (tab <= 0) return null
            val size = line.substring(tab + 1).toLongOrNull() ?: return null
            val name = line.substring(0, tab)
            val file = File(dir, name)
            if (!file.isFile || file.length() != size) return null
            present.add(name)
        }
        if (present.any { it !in model.required }) return null
        return if (model.anyOf) {
            if (present.isNotEmpty()) dir else null
        } else {
            if (model.required.all { it in present }) dir else null
        }
    }

    fun paths(): SpeakerModelPaths? {
        val segDir = installedDir(SpeakerModelCatalog.segmentation) ?: return null
        val embDir = installedDir(SpeakerModelCatalog.embedding) ?: return null
        val seg = File(segDir, "model.int8.onnx").takeIf { it.isFile }
            ?: File(segDir, "model.onnx").takeIf { it.isFile }
            ?: return null
        val emb = File(embDir, SpeakerModelCatalog.EMBEDDING_FILE).takeIf { it.isFile } ?: return null
        return SpeakerModelPaths(seg.absoluteFile, emb.absoluteFile)
    }

    fun delete(model: SpeakerModel) {
        File(root, model.id).deleteRecursively()
        partFile(model).delete()
    }

    fun install(model: SpeakerModel, onProgress: (Long, Long) -> Unit, cancelled: () -> Boolean) {
        root.mkdirs()
        partsDir.mkdirs()
        val part = partFile(model)
        download(model.url, part, model.bytes, cancelled) { done ->
            onProgress(done.coerceAtMost(model.bytes), model.bytes)
        }
        val staging = File(root, ".${model.id}.tmp")
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("无法创建模型目录")
        try {
            if (model.archive) {
                extractTarBz2(part, staging)
                flatten(staging)
                // 压缩包内目录层级不完全确定：把关键文件从子目录挪到顶层。
                for (name in model.required) {
                    val top = File(staging, name)
                    if (top.isFile) continue
                    val found = staging.walkTopDown().firstOrNull { it.isFile && it.name == name } ?: continue
                    found.copyTo(top, overwrite = true)
                }
            } else {
                part.copyTo(File(staging, model.url.substringAfterLast('/')), overwrite = true)
            }
            val present = model.required.filter { File(staging, it).isFile && File(staging, it).length() > 0 }
            if (!model.anyOf) check(present.size == model.required.size) { "模型文件不完整" }
            check(present.isNotEmpty()) { "压缩包缺少模型文件" }
            val entries = present.map { "$it\t${File(staging, it).length()}" }
            File(staging, ".ready").writeText(entries.joinToString("\n"))
            val dest = File(root, model.id)
            dest.deleteRecursively()
            check(staging.renameTo(dest)) { "无法保存模型" }
            part.delete()
            onProgress(model.bytes, model.bytes)
        } catch (error: Throwable) {
            staging.deleteRecursively()
            throw error
        }
    }

    private fun partFile(model: SpeakerModel) = File(partsDir, model.id + ".part")

    private fun download(url: String, dest: File, expected: Long, cancelled: () -> Boolean, progress: (Long) -> Unit) {
        dest.parentFile?.mkdirs()
        var attempts = 0
        while (true) {
            attempts++
            var have = if (dest.isFile) dest.length() else 0L
            if (have > expected) {
                dest.delete()
                have = 0L
            }
            if (have == expected) {
                progress(have)
                return
            }
            if (have > 0) progress(have)
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "overlay-translator-interpreter")
                setRequestProperty("Accept-Encoding", "identity")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            var retry = false
            try {
                val code = conn.responseCode
                if (code == 416) {
                    dest.delete()
                    if (attempts >= 3) throw IOException("下载失败 HTTP 416")
                    retry = true
                } else if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("下载失败 HTTP $code")
                } else {
                    val append = code == HttpURLConnection.HTTP_PARTIAL && have > 0
                    val total = if (code == HttpURLConnection.HTTP_PARTIAL)
                        conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    else conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
                    if (!append) have = 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(dest, append).use { out ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                if (cancelled()) throw SpeakerModelCancelled()
                                val read = input.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                have += read
                                progress(have)
                            }
                        }
                    }
                    val size = dest.length()
                    if (size == expected || (total != null && total > 0 && size == total)) {
                        progress(size)
                        return
                    }
                    if (attempts >= 3) throw IOException("下载不完整（$size/$expected 字节），请重试")
                    retry = true
                }
            } catch (e: SpeakerModelCancelled) {
                throw e
            } catch (e: IOException) {
                if (attempts >= 3) throw e
                retry = true
            } finally {
                conn.disconnect()
            }
            if (retry) continue
        }
    }

    private fun extractTarBz2(archive: File, dest: File) {
        val rootDir = dest.canonicalFile
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive))).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val target = File(dest, entry.name).canonicalFile
                    if (target != rootDir && !target.path.startsWith(rootDir.path + File.separator)) {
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

    // 分段模型压缩包把所有文件放在一个顶层目录里；摊平后直接放在模型目录下。
    private fun flatten(dir: File) {
        val entries = dir.listFiles().orEmpty()
        if (entries.size != 1 || !entries[0].isDirectory) return
        val sub = entries[0]
        for (child in sub.listFiles().orEmpty()) {
            val target = File(dir, child.name)
            if (target.exists()) target.deleteRecursively()
            if (!child.renameTo(target)) {
                child.copyRecursively(target, overwrite = true)
                child.deleteRecursively()
            }
        }
        sub.deleteRecursively()
    }
}

// 模型下载不绑定对话框：关掉窗口继续下，重开能看到进度；下载线程用后台优先级，不抢播放。
class SpeakerModelDownloads private constructor(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val store = SpeakerModelStore(app)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "speaker-model-download").apply { isDaemon = true }
    }
    private val states = mutableMapOf<String, State>()
    private val cancels = mutableMapOf<String, AtomicBoolean>()
    private val listeners = mutableSetOf<() -> Unit>()

    data class State(val downloading: Boolean, val done: Long, val total: Long, val notice: String?)

    fun state(model: SpeakerModel): State = states[model.id] ?: State(false, 0L, model.bytes, null)

    fun isBusy(): Boolean = states.values.any { it.downloading }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
        listener()
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun publish() {
        for (listener in listeners.toList()) listener()
    }

    fun start(model: SpeakerModel) {
        if (isBusy()) return
        val cancel = AtomicBoolean(false)
        cancels[model.id] = cancel
        states[model.id] = State(true, 0L, model.bytes, null)
        publish()
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var lastPercent = -1
            val result = runCatching {
                store.install(model, { done, total ->
                    val percent = if (total > 0) (done * 100 / total).toInt() else 0
                    if (percent != lastPercent) {
                        lastPercent = percent
                        main.post {
                            val current = states[model.id]
                            if (current != null && current.downloading) {
                                states[model.id] = current.copy(done = done, total = total)
                                publish()
                            }
                        }
                    }
                }) { cancel.get() }
            }
            main.post {
                cancels.remove(model.id)
                val error = result.exceptionOrNull()
                states[model.id] = when {
                    error == null -> State(false, model.bytes, model.bytes, null)
                    error is SpeakerModelCancelled -> State(false, 0L, model.bytes, "已取消，下次下载会续传")
                    else -> State(false, 0L, model.bytes, "下载失败：" + (error.message ?: "网络错误"))
                }
                publish()
                when {
                    error == null -> Toast.makeText(app, "${model.title} 下载完成", Toast.LENGTH_SHORT).show()
                    error !is SpeakerModelCancelled ->
                        Toast.makeText(app, "下载失败：${error.message ?: "网络错误"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun cancel(model: SpeakerModel) {
        cancels[model.id]?.set(true)
    }

    fun delete(model: SpeakerModel) {
        if (isBusy()) return
        worker.execute {
            store.delete(model)
            main.post {
                states.remove(model.id)
                publish()
            }
        }
    }

    companion object {
        @Volatile private var instance: SpeakerModelDownloads? = null

        fun get(context: Context): SpeakerModelDownloads =
            instance ?: synchronized(this) {
                instance ?: SpeakerModelDownloads(context.applicationContext).also { instance = it }
            }
    }
}

package app.interpreter.bili

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder

class AudioException(message: String) : Exception(message)

// 16 kHz 单声道浮点 PCM；下标 0 对应视频时间 baseMs。
class PcmWindow(val baseMs: Long, val samples: FloatArray, val sampleRate: Int = 16_000)

// 从 B 站 DASH 音轨取视频原声：解析音轨地址、下载到 cacheDir/multi-speaker/<cid>/、按媒体区间解码。
// 独立于 WebView 播放音量，也不修改播放器状态；任何失败都抛 AudioException，由上层回退单音色。
class AudioSource(context: Context, private val folder: String = "multi-speaker") {
    private val cache = context.applicationContext.cacheDir
    private val root = File(cache, folder)

    // 只保留指定分 P 的缓存；传 null 清空。
    fun cleanup(keepCid: Long?) {
        val dirs = root.listFiles().orEmpty()
        for (dir in dirs) {
            if (keepCid != null && dir.name == keepCid.toString()) continue
            runCatching { dir.deleteRecursively() }
        }
    }

    fun prepare(clip: Clip, cookie: String?, onStatus: (String, Int?) -> Unit, cancelled: () -> Boolean): File {
        // ASR publishes only complete files. The independent speaker worker may reuse those
        // files but must never delete a file while recognition is still reading it.
        if (folder == "multi-speaker") {
            val shared = File(cache, "asr-audio/${clip.cid}")
            val sharedFile = File(shared, "audio.m4a")
            val length = runCatching { File(shared,"audio.ready").readText().substringAfter('\t').trim().toLong() }.getOrNull()
            if (length != null && length > 0 && sharedFile.length() == length) return sharedFile
        }
        val dir = File(root, clip.cid.toString())
        val file = File(dir, "audio.m4a")
        val part = File(dir, "audio.part")
        val marker = File(dir, "audio.ready")
        val cached = runCatching {
            val line = marker.readLines().firstOrNull() ?: return@runCatching false
            val size = line.substringAfter('\t', "").toLongOrNull() ?: return@runCatching false
            file.isFile && file.length() == size && size > 0
        }.getOrDefault(false)
        if (cached) return file
        dir.mkdirs()
        var lastError = "音轨不可用"

        fun attempt(url: String): Boolean {
            return try {
                onStatus("正在下载音轨", null)
                downloadAudio(url, part, cancelled) { done, total ->
                    val percent = if (total != null && total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else null
                    onStatus("正在下载音轨", percent)
                }
                if (file.exists()) file.delete()
                if (!part.renameTo(file)) {
                    part.copyTo(file, overwrite = true)
                    part.delete()
                }
                val size = file.length()
                if (size <= 0) throw IOException("音轨下载为空")
                runCatching { marker.writeText("audio\t$size") }
                true
            } catch (e: TaskCancelled) {
                throw e
            } catch (e: Throwable) {
                lastError = e.message?.take(80) ?: "音轨下载失败"
                false
            }
        }

        fun candidates(streams: List<BiliAudio>): List<String> {
            val urls = ArrayList<String>()
            if (streams.isNotEmpty()) {
                val first = streams[0]
                urls.add(first.url)
                urls.addAll(first.backups)
                // 低码率流失败时再试次低码率的主地址。
                if (streams.size > 1) urls.add(streams[1].url)
            }
            return urls
        }

        var streams = try {
            Bili.audio(clip, cookie)
        } catch (e: TaskCancelled) {
            throw e
        } catch (e: Throwable) {
            throw AudioException("音轨解析失败：${e.message?.take(80) ?: "网络错误"}")
        }
        passLoop@ for (pass in 0 until 2) {
            if (pass == 1) {
                if (cancelled()) throw TaskCancelled()
                streams = try {
                    Bili.audio(clip, cookie)
                } catch (e: Throwable) {
                    break@passLoop
                }
            }
            for (url in candidates(streams)) {
                if (cancelled()) throw TaskCancelled()
                if (attempt(url)) return file
            }
        }
        throw AudioException(lastError)
    }

    private fun downloadAudio(url: String, dest: File, cancelled: () -> Boolean, onProgress: (Long, Long?) -> Unit) {
        dest.parentFile?.mkdirs()
        var restarted = false
        while (true) {
            var have = if (dest.isFile) dest.length() else 0L
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", Bili.PLAYER_UA)
                setRequestProperty("Referer", "https://www.bilibili.com/")
                setRequestProperty("Accept-Encoding", "identity")
                if (have > 0) setRequestProperty("Range", "bytes=$have-")
            }
            try {
                val code = conn.responseCode
                if (code == 416) {
                    dest.delete()
                    if (restarted) throw IOException("音轨下载失败 HTTP 416")
                    restarted = true
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    throw IOException("音轨下载失败 HTTP $code")
                }
                val append = code == HttpURLConnection.HTTP_PARTIAL && have > 0
                val total = if (code == HttpURLConnection.HTTP_PARTIAL)
                    conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                else conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
                if (!append) have = 0L
                onProgress(have, total)
                conn.inputStream.use { input ->
                    FileOutputStream(dest, append).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled()) throw TaskCancelled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            have += read
                            onProgress(have, total)
                        }
                    }
                }
                val size = dest.length()
                if (total != null && size != total) throw IOException("音轨下载不完整（$size/$total 字节）")
                if (size <= 0) throw IOException("音轨下载为空")
                return
            } catch (e: TaskCancelled) {
                throw e
            } finally {
                conn.disconnect()
            }
        }
    }

    // 解码 [startMs, endMs)：定位到窗口起点之前的同步样本，MediaCodec 输出后按时间戳裁剪，
    // 混成单声道并线性重采样到 16 kHz，输出长度固定为 (end-start)*16 个采样点。
    fun decode(file: File, startMs: Long, endMs: Long, cancelled: () -> Boolean): PcmWindow =
        decodeCached(file,startMs,endMs,null,cancelled)

    internal fun decodeCached(file: File, startMs: Long, endMs: Long, windows: PcmWindowCache?,
                              cancelled: () -> Boolean): PcmWindow {
        if (cancelled()) throw TaskCancelled()
        windows?.find(startMs,endMs)?.let { return it }
        if (endMs <= startMs) return PcmWindow(startMs, FloatArray(0))
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var mime: String? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) {
                    trackIndex = i
                    mime = m
                    break
                }
            }
            val audioMime = mime
            if (trackIndex < 0 || audioMime == null) throw AudioException("音轨中没有音频轨")
            val format = extractor.getTrackFormat(trackIndex)
            extractor.selectTrack(trackIndex)
            val startUs = startMs * 1000L
            val endUs = endMs * 1000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val originUs = extractor.sampleTime
            windows?.find(startMs,endMs,originUs)?.let { return it }
            val codec = MediaCodec.createDecoderByType(audioMime)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var reachedEnd = false
            var sampleRate = 0
            var channels = 0
            val resampler = PcmResampler(startMs,endMs)
            while (!outputDone && !reachedEnd) {
                if (cancelled()) throw TaskCancelled()
                // Fill empty input slots before blocking for output. When no input
                // can be queued, wait in the codec instead of spinning on the CPU.
                var fed = false
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(0L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        if (buf == null) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                        } else {
                            val size = extractor.readSampleData(buf, 0)
                            val timeUs = extractor.sampleTime
                            if (size < 0 || timeUs < 0 || timeUs > endUs + 250_000L) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, timeUs, 0)
                                extractor.advance()
                                fed = true
                            }
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, if (fed) 0L else 5_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = codec.outputFormat
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIdx >= 0 -> {
                        if (sampleRate <= 0 || channels <= 0) {
                            runCatching {
                                val outFormat = codec.outputFormat
                                sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                        }
                        if (info.size > 0 && sampleRate > 0 && channels > 0) {
                            val buf = codec.getOutputBuffer(outIdx)
                            if (buf != null) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val shorts = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val frames = info.size / (2 * channels)
                                reachedEnd = resampler.accept(shorts,info.presentationTimeUs,frames,sampleRate,channels)
                            }
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(outIdx, false)
                        if (eos) outputDone = true
                    }
                }
            }

            if (cancelled()) throw TaskCancelled()
            return resampler.finish(sampleRate).also { windows?.put(originUs,it) }
        } catch (e: TaskCancelled) {
            throw e
        } catch (e: AudioException) {
            throw e
        } catch (e: Throwable) {
            throw AudioException("音轨解码失败：${e.message?.take(80) ?: e.javaClass.simpleName}")
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }
}

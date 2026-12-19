package app.interpreter.bili

import java.io.File
import java.io.RandomAccessFile

// Cached files are never passed directly to MediaPlayer. The queue owns only its scratch copy.
class DubbingAudioCache(cacheDir: File, private val limit: Long = 192L * 1024 * 1024) {
    private val dir = File(cacheDir,"dubbing-audio")
    private val added = java.util.concurrent.atomic.AtomicInteger()

    private fun valid(file: File): Boolean = runCatching {
        RandomAccessFile(file,"r").use {
            it.length() > 44 && it.readInt() == 0x52494646 &&
                Integer.reverseBytes(it.readInt()).toLong() + 8 == it.length() && it.readInt() == 0x57415645
        }
    }.getOrDefault(false)

    fun render(identity: String, target: File, synthesize: () -> Boolean): Boolean {
        val entry = File(dir,digestKey(identity)+".wav")
        if (entry.isFile && valid(entry)) {
            if (runCatching { entry.copyTo(target,overwrite=true) }.isSuccess) {
                entry.setLastModified(System.currentTimeMillis())
                return true
            }
        }
        if (!synthesize()) return false
        if (!valid(target)) return false
        runCatching {
            dir.mkdirs()
            val temp = File.createTempFile("tts-", ".part", dir)
            try {
                target.copyTo(temp,overwrite=true)
                if (!temp.renameTo(entry)) return@runCatching
            } finally { temp.delete() }
            if (added.getAndIncrement() % 16 == 0) {
                val files = dir.listFiles().orEmpty().filter { it.extension == "wav" }
                var bytes = files.sumOf { it.length() }
                for (file in files.sortedBy { it.lastModified() }) {
                    if (bytes <= limit) break
                    val size = file.length()
                    if (file.delete()) bytes -= size
                }
            }
        }
        return true
    }
}

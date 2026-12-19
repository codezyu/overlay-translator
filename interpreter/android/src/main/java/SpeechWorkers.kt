package app.interpreter.bili

import java.util.concurrent.Executors

// Lazy single workers isolate slow providers while preserving native model ownership.
internal class SpeechWorkers : AutoCloseable {
    private fun lane(name:String) = Executors.newSingleThreadExecutor { task ->
        Thread(task,"interpreter-$name").apply { isDaemon = true }
    }
    val local = lane("tts")
    val personal = lane("personal")
    val network = lane("cloud")
    val systemAudio = lane("system-audio")

    fun discard(file: java.io.File) = discardSpeechFile(systemAudio,file)

    override fun close() {
        listOf(local,personal,network,systemAudio).forEach { it.shutdown() }
    }
}

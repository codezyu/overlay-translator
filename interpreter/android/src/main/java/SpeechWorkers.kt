package app.interpreter.bili

import java.util.concurrent.Executors

// Native engines keep a single owner each. Personal voices share one WebGPU
// session, with two workers for independent cache checks and WAV processing.
internal class SpeechWorkers : AutoCloseable {
    private fun lane(name:String) = Executors.newSingleThreadExecutor { task ->
        Thread(task,"interpreter-$name").apply { isDaemon = true }
    }
    val local = lane("tts")
    val alternate = lane("alternate")
    val personal = Executors.newFixedThreadPool(ResourceScheduler.MAX_JOBS) { task ->
        Thread(task,"interpreter-personal").apply { isDaemon = true }
    }
    val network = lane("cloud")
    val systemAudio = lane("system-audio")

    fun discard(file: java.io.File) = discardSpeechFile(systemAudio,file)

    override fun close() {
        listOf(local,alternate,personal,network,systemAudio).forEach { it.shutdown() }
    }
}

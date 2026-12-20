package app.interpreter.bili

import java.io.File

object SpeechOutput {
    fun prepare(file:File, particleLimitMs:Int=0, measured:(Int)->Unit = {}):Boolean {
        if (!file.isFile || file.length()==0L) return false
        if (file.length() !in 44..24_000_000L) return true
        val bytes = editMonoWave(file.readBytes()) { pcm,rate ->
            limitInterjection(trimQuietEdges(pcm,rate),rate,particleLimitMs).also {
                balancePcm(it,rate)
                measured((it.size*1000L/rate).toInt())
            }
        }
        file.writeBytes(bytes)
        return true
    }
}

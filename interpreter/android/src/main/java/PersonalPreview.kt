package app.interpreter.bili

import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors

internal class PersonalPreview(private val cache:File,private val notice:(String)->Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var audio:MediaPlayer? = null
    @Volatile private var ticket = 0
    fun stop() {
        ticket++
        audio?.release()
        audio = null
    }

    fun play(file:File) {
        stop()
        runCatching {
            val player = MediaPlayer()
            audio = player
            player.setOnPreparedListener { if (it === audio) it.start() }
            player.setOnCompletionListener { if (it === audio) stop() }
            player.setOnErrorListener { p,_,_ ->
                if (p === audio) { stop(); notice("无法播放这段音频") }
                true
            }
            player.setDataSource(file.path)
            player.prepareAsync()
        }.onFailure { stop(); notice("无法播放这段音频") }
    }

    fun preview(v:PersonalVoice) {
        stop()
        val seq = ticket
        notice("正在本机合成，首次加载需要一点时间")
        worker.execute {
            if (seq != ticket) return@execute
            val result = runCatching {
                val tmp = File.createTempFile("personal-", ".wav",cache)
                try { PersonalVoices.render(v.id,"你好，今天我们来聊聊，为什么有些声音一听就能认出来。",tmp) { seq == ticket } }
                catch (e:Throwable) { tmp.delete(); throw e }
                tmp
            }
            main.post {
                if (seq == ticket) result.fold(::play) { notice(it.message ?: "合成失败") }
                result.getOrNull()?.delete()
            }
        }
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor { Thread(it,"interpreter-preview") }
    }
}

package app.interpreter.bili

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// 音色包下载不绑定对话框：关掉窗口继续下，重开窗口能看到进度；下载线程用后台优先级，不抢播放。
class VoicePackDownloads private constructor(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val store = VoicePackStore(app)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "voice-pack-download").apply { isDaemon = true }
    }
    private val states = mutableMapOf<String, State>()
    private val cancels = mutableMapOf<String, AtomicBoolean>()
    private val listeners = mutableSetOf<() -> Unit>()

    data class State(val downloading: Boolean, val done: Long, val total: Long, val notice: String?)

    fun state(pack: VoicePack): State = states[pack.id] ?: State(false, 0L, pack.bytes, null)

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

    fun start(pack: VoicePack) {
        if (isBusy()) return
        val cancel = AtomicBoolean(false)
        cancels[pack.id] = cancel
        states[pack.id] = State(true, 0L, pack.bytes, null)
        publish()
        worker.execute {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            var lastPercent = -1
            val result = runCatching {
                store.install(pack, { done, total ->
                    val percent = if (total > 0) (done * 100 / total).toInt() else 0
                    if (percent != lastPercent) {
                        lastPercent = percent
                        main.post {
                            val current = states[pack.id]
                            if (current != null && current.downloading) {
                                states[pack.id] = current.copy(done = done, total = total)
                                publish()
                            }
                        }
                    }
                }) { cancel.get() }
            }
            main.post {
                cancels.remove(pack.id)
                val error = result.exceptionOrNull()
                states[pack.id] = when {
                    error == null -> State(false, pack.bytes, pack.bytes, null)
                    error is VoicePackCancelled -> State(false, 0L, pack.bytes, "已取消，下次下载会续传")
                    else -> State(false, 0L, pack.bytes, "下载失败：" + (error.message ?: "网络错误"))
                }
                publish()
                when {
                    error == null -> Toast.makeText(app, "${pack.title} 下载完成", Toast.LENGTH_SHORT).show()
                    error !is VoicePackCancelled ->
                        Toast.makeText(app, "下载失败：${error.message ?: "网络错误"}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun cancel(pack: VoicePack) {
        cancels[pack.id]?.set(true)
    }

    fun delete(pack: VoicePack) {
        if (isBusy()) return
        worker.execute {
            store.delete(pack)
            main.post {
                states.remove(pack.id)
                publish()
            }
        }
    }

    companion object {
        @Volatile private var instance: VoicePackDownloads? = null

        fun get(context: Context): VoicePackDownloads =
            instance ?: synchronized(this) {
                instance ?: VoicePackDownloads(context.applicationContext).also { instance = it }
            }
    }
}

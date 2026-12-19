package app.interpreter.bili

import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

// A retry belongs to the resolved input, never to the player or to a different video.
// All access is on the UI thread. The action only enqueues the new analysis.
internal class ScriptRetry {
    private class Pending(val generation: Int, val link: String, val run: () -> Unit)
    private var pending: Pending? = null

    fun failed(generation: Int, link: String, run: () -> Unit) {
        pending = Pending(generation,link,run)
    }

    fun available(generation: Int, link: String, changed: Boolean): Boolean {
        val p = pending ?: return false
        return !changed && p.generation == generation && p.link == link
    }

    fun take(generation: Int, link: String, changed: Boolean): (() -> Unit)? {
        if (!available(generation,link,changed)) return null
        return pending?.run.also { clear() }
    }

    fun clear() { pending = null }
}

internal fun analysisFailure(e: Exception): String = when (e) {
    is UnknownHostException -> "无法解析服务地址，请检查网络"
    is SocketTimeoutException -> "请求超时"
    is ConnectException -> "无法连接服务"
    is SSLException -> "安全连接失败"
    is SocketException, is EOFException -> "服务连接中断"
    is FileNotFoundException -> "无法读取本地文件"
    is IOException -> "读取数据失败"
    is org.json.JSONException -> "返回数据格式异常"
    is IllegalStateException, is AudioException -> e.message?.substringBefore('?')?.take(80)
        ?: "配音分析失败"
    else -> "请检查服务配置或模型文件"
}

package app.interpreter.bili

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

// This WebView has no network access or page navigation. Never install its bridge on the video player.
class ZonosRuntime(private val app: Context, private val root: File) {
    private val main = Handler(Looper.getMainLooper())
    private var view: WebView? = null
    private var ready = false
    @Volatile private var initialized = false
    private var seq = 0
    private class Job(val id: Int, val data: ByteArray, val text: String?) {
        val speech = PersonalSpeech.forText(text)
        val done = CountDownLatch(1)
        val result = StringBuilder()
        var error = ""
    }
    @Volatile private var job: Job? = null
    private val idle = Runnable { if (job == null) dispose() }
    private fun dispose() {
        initialized = false
        view?.destroy()
        view = null
        ready = false
    }
    private fun dispatch() {
        val j = job ?: return
        if (j.text == "") {
            view?.evaluateJavascript("window.warmVoice(${j.id})", null)
            return
        }
        val text = j.text?.let { JSONObject.quote(it) } ?: "null"
        view?.evaluateJavascript("window.processVoice(${j.id},$text,${j.speech.aligned},${j.speech.direct})", null)
    }
    inner class Bridge {
        @JavascriptInterface fun ready() { main.post { ready = true; dispatch() } }
        @JavascriptInterface fun input(id: Int): String = job?.takeIf { it.id == id }?.let {
            Base64.encodeToString(it.data,Base64.NO_WRAP)
        }.orEmpty()
        @JavascriptInterface fun chunk(id: Int, value: String) {
            job?.takeIf { it.id == id && it.result.length < 16000000 }?.result?.append(value)
        }
        @JavascriptInterface fun finish(id: Int, error: String) {
            job?.takeIf { it.id == id }?.let { it.error = error; it.done.countDown() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun launch() {
        val w = WebView(app)
        view = w
        w.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
        }
        w.addJavascriptInterface(Bridge(),"Voice")
        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true
            override fun shouldInterceptRequest(v: WebView, req: WebResourceRequest): WebResourceResponse {
                val path = req.url.path.orEmpty().removePrefix("/")
                fun missing() = WebResourceResponse("text/plain","utf-8",404,"Missing",emptyMap(),null)
                if (req.url.host != "voice.invalid" || ".." in path) return missing()
                return try {
                    val mime = when(path.substringAfterLast('.')) {
                        "html" -> "text/html"
                        "js" -> "application/javascript"
                        "json" -> "application/json"
                        else -> "application/octet-stream"
                    }
                    val stream = when {
                        path == "models/voices/voices.json" -> "[]".byteInputStream()
                        // The bundled worker enables short-text alignment only when
                        // the Mandarin heads are available at model initialization.
                        path == "models/laci/index.json" || path == "models/laci/zonos3_mini_heads_zh.json" ->
                            app.assets.open("zonos/" + path.removePrefix("models/"))
                        path.startsWith("models/") -> File(root,path.removePrefix("models/").replace('/','_')).inputStream()
                        path in listOf("index.html","client.js","worker.js","codec-worker.js") -> app.assets.open("zonos/$path")
                        else -> return missing()
                    }
                    WebResourceResponse(mime,null,stream)
                } catch (_: Exception) { missing() }
            }
            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === v) {
                    job?.let { Bridge().finish(it.id,"GPU 进程已退出") }
                    dispose()
                }
                return true
            }
        }
        w.loadUrl("https://voice.invalid/index.html")
    }

    // Accessed through the single PersonalVoices admission queue.
    internal fun warmUp() {
        if (!initialized) run(ByteArray(0),"",40L)
    }

    fun run(input: ByteArray, text: String? = null, timeoutSeconds: Long = 90): ByteArray {
        check(Looper.myLooper() != Looper.getMainLooper())
        val j = Job(++seq,input,text)
        job = j
        main.removeCallbacks(idle)
        main.post {
            runCatching { if (view == null) launch() else if (ready) dispatch() }
                .onFailure { Bridge().finish(j.id,"无法启动 WebView") }
        }
        try {
            if (!j.done.await(timeoutSeconds,TimeUnit.SECONDS))
                throw java.util.concurrent.TimeoutException("ZONOS3 超时，请检查 WebView 和模型")
            check(j.error.isBlank()) { j.error.take(150) }
            if (text != null) initialized = true
            if (text == "") return ByteArray(0)
            val output = Base64.decode(j.result.toString(),Base64.DEFAULT).also {
                check(if (text == null) it.size == 896 else it.size > 44) { "音色数据不完整" }
            }
            return j.speech.finish(output)
        } finally {
            job = null
            if (j.done.count != 0L || j.error.isNotEmpty()) main.post { dispose() }
            else main.postDelayed(idle,90000)
        }
    }
}

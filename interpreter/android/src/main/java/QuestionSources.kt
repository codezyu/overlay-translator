package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/** No reference to the interpreter player. An excerpt only creates a WebView on demand. */
internal class QuestionSources(private val host: Activity, private val loginChanged: () -> Unit) {
    private var current: PlayerPage? = null
    private var list: PlayerPage? = null
    private var viewer: WebView? = null

    fun original(clip: Clip, text: VideoTranscript) {
        val page = PlayerPage(host,"原文 · ${text.rows.size} 条")
        list = page
        page.end.apply {
            visibility = View.VISIBLE
            this.text = "复制"
            setOnClickListener {
                val value = text.rows.joinToString("\n") { "${text.quote(it).label}  ${it.text}" }
                if (value.length > 300_000) {
                    Toast.makeText(host,"原文太长，请点时间后选取片段复制",Toast.LENGTH_SHORT).show()
                } else {
                    host.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("视频原文",value))
                    Toast.makeText(host,"已复制带时间的原文",Toast.LENGTH_SHORT).show()
                }
            }
        }
        val rows = text.rows
        val items = ListView(host).apply {
            setPadding(page.dp(16),0,page.dp(16),0)
            adapter = object : BaseAdapter() {
                override fun getCount() = rows.size
                override fun getItem(position: Int) = rows[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = (convertView as? TextView) ?: page.text("",15f,"#E1EAF8").apply {
                        setPadding(page.dp(5),page.dp(16),page.dp(5),page.dp(16))
                    }
                    val cue = rows[position]
                    val time = text.quote(cue).label
                    row.text = android.text.SpannableString("$time   ${cue.text}").apply {
                        setSpan(android.text.style.ForegroundColorSpan(Color.parseColor("#6DE3C5")),0,time.length,0)
                    }
                    return row
                }
            }
            setOnItemClickListener { _,_,n,_ ->
                val cue = rows[n]
                preview(clip,text.quote(cue).copy(text=cue.text))
            }
        }
        page.replaceBody(items)
        page.dialog.setOnDismissListener { list = null }
        page.show()
    }

    fun login() = show(null,null)
    fun preview(clip: Clip, quote: SourceQuote) {
        if (!clip.allParts) return show(clip,quote)
        val span = quote.part ?: return
        if (clip.wholeCollection && !Regex("BV[A-Za-z0-9]{10}").matches(span.bvid)) return
        val target = clip.copy(id=span.bvid.ifBlank { clip.id },cid=span.cid,
            title="${span.prefix} · "+clip.title.removePrefix("全部 P · "))
        show(target,quote.local(),if (clip.wholeCollection) span.page else null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun show(clip: Clip?, quote: SourceQuote?, memberPage: Int? = null) {
        current?.dialog?.dismiss()
        val page = PlayerPage(host,if (clip == null) "登录 B 站" else "原声片段")
        current = page
        val web = WebView(host).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val domain = request.url.host.orEmpty()
                    return request.url.scheme != "https" || !(domain=="bilibili.com" || domain.endsWith(".bilibili.com"))
                }
            }
        }
        viewer = web
        val root = page.content
        root.addView(web,MATCH_PARENT,page.dp(if (clip == null) 620 else 205))
        val hint = page.text("",14f).apply { setPadding(0,page.dp(14),0,page.dp(10)) }
        root.addView(hint)
        fun navigate() {
            if (clip == null) {
                web.loadUrl("https://passport.bilibili.com/login")
                return
            }
            hint.text = "正在定位原片…"
            web.loadUrl("https://player.bilibili.com/player.html?${if (memberPage == null) clip.playerParams else clip.params+"&page="+memberPage}&autoplay=0&danmaku=0&t=${requireNotNull(quote).start/1000}")
        }
        if (clip != null && quote != null) {
            root.addView(page.text(quote.text,17f,"#F5F8FF").apply { setTextIsSelectable(true) })
            root.addView(page.text(clip.title,13f).apply { setPadding(0,page.dp(16),0,0) })
            var attempt = 0
            fun locate(reload: Boolean) {
                val token = ++attempt
                val start = SystemClock.elapsedRealtime()
                if (reload) navigate()
                val target = quote.start.coerceAtLeast(0)/1000.0
                fun checkVideo() {
                    if (viewer !== web || token != attempt) return
                    if (SystemClock.elapsedRealtime()-start > 15_000) {
                        val detail = "原片暂未就绪 · ${mediaTime(quote.start)}，点右上角重试"
                        hint.text = detail
                        page.end.text = "重试"
                        return
                    }
                    if (!isPlayerPage(web.url)) {
                        web.postDelayed({ checkVideo() },300)
                        return
                    }
                    web.evaluateJavascript("""(()=>{
                        const v=document.querySelector('video');
                        if(!v || v.readyState<1 || v.seeking) return false;
                        if(Math.abs(v.currentTime-$target)<0.35) return true;
                        v.currentTime=$target;
                        return false;
                    })()""") { result ->
                        if (viewer !== web || token != attempt) return@evaluateJavascript
                        if (result == "true") {
                            hint.text = host.getString(R.string.question_reference_ready,mediaTime(quote.start),mediaTime(quote.end))
                            page.end.text = "重新定位"
                        } else web.postDelayed({ checkVideo() },350)
                    }
                }
                web.postDelayed({ checkVideo() },300)
            }
            page.end.apply {
                text = "重新定位"
                visibility = View.VISIBLE
                setOnClickListener { locate(text=="重试") }
            }
            locate(true)
        } else {
            hint.text = "登录完成后，点右上角返回问答。"
            page.end.apply {
                visibility = View.VISIBLE
                text = "完成"
                setOnClickListener { page.dialog.dismiss() }
            }
            navigate()
        }
        page.dialog.setOnDismissListener {
            web.stopLoading()
            root.removeView(web)
            web.destroy()
            if (viewer === web) {
                current = null
                viewer = null
            }
            if (clip == null && !host.isDestroyed) {
                CookieManager.getInstance().flush()
                loginChanged()
            }
        }
        page.show()
    }

    fun pause() {
        viewer?.let { if (isPlayerPage(it.url)) it.evaluateJavascript("document.querySelector('video')?.pause()",null) }
    }
    fun close() {
        current?.dialog?.dismiss()
        list?.dialog?.dismiss()
    }
}

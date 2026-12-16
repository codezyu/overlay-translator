package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.view.inputmethod.EditorInfo
import android.os.*
import android.view.*
import android.webkit.*
import android.widget.*
import org.json.JSONTokener
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var input: EditText
    private lateinit var titleView: TextView
    private lateinit var playback: TextView
    private lateinit var caption: TextView
    private val worker = Executors.newFixedThreadPool(2)
    private val timer = Handler(Looper.getMainLooper())
    private var generation = 0
    private var clip: Clip? = null
    private var track: Track? = null
    private var login = false
    private var seekCount = 0
    private var volume = 0.2
    private lateinit var voice: Narrator
    private var enabledVoice = true
    private var foreground = false
    private external fun active(bounds: LongArray,time: Long): Int

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        System.loadLibrary("timeline")
        setContentView(R.layout.player)
        val screen = findViewById<ScrollView>(R.id.screen)
        screen.setOnApplyWindowInsetsListener { v,i ->
            @Suppress("DEPRECATION")
            v.setPadding(0,i.systemWindowInsetTop,0,i.systemWindowInsetBottom)
            i
        }
        input = findViewById(R.id.link)
        titleView = findViewById(R.id.video_title)
        playback = findViewById(R.id.playback)
        caption = findViewById(R.id.caption)
        findViewById<View>(R.id.stage).apply {
            clipToOutline = true
            addOnLayoutChangeListener { _,l,_,r,_,oldL,_,oldR,_ ->
                if (r-l != oldR-oldL) resizeStage()
            }
        }
        input.setText(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
        input.setOnEditorActionListener { _,action,_ ->
            if (action == EditorInfo.IME_ACTION_GO) load()
            false
        }
        fun action(id: Int, click: () -> Unit) {
            findViewById<Button>(id).setOnClickListener { click() }
        }
        action(R.id.load) { load() }
        action(R.id.demo) { input.setText("https://b23.tv/NvwAroa"); load() }
        action(R.id.login) {
            voice.reset()
            generation++
            track = null
            clip = null
            showLogin(true)
            titleView.text = "请在 B 站页面登录，完成后返回播放器"
            web.loadUrl("https://passport.bilibili.com/login")
        }
        web=findViewById<WebView>(R.id.web).apply {
            settings.javaScriptEnabled=true
            settings.domStorageEnabled=true
            settings.mediaPlaybackRequiresUserGesture=false
            settings.allowFileAccess=false
            settings.allowContentAccess=false
            webViewClient=object: WebViewClient(){
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean {
                    val host=request.url.host.orEmpty()
                    return request.url.scheme!="https" || !(host=="bilibili.com" || host.endsWith(".bilibili.com"))
                }
            }
        }
        action(R.id.back_to_player) {
            CookieManager.getInstance().flush()
            if (input.text.isNotBlank()) load() else {
                showLogin(false)
                web.loadUrl("about:blank")
                titleView.text="请选择视频"
            }
        }
        action(R.id.play) { js("v.dataset.playError='';v.play().catch(e=>v.dataset.playError=e.name)") }
        action(R.id.pause) { voice.pause();js("v.pause()") }
        action(R.id.forward) { voice.pause();js("v.currentTime=Math.min(v.duration,v.currentTime+30)") }
        val vol=findViewById<TextView>(R.id.volume_label)
        findViewById<SeekBar>(R.id.volume).apply {
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                override fun onStartTrackingTouch(s:SeekBar){}
                override fun onStopTrackingTouch(s:SeekBar){}
                override fun onProgressChanged(s:SeekBar,i:Int,user:Boolean){
                    volume=i/100.0;vol.text="视频原声    $i%";js("v.volume=$volume;v.muted=${i==0}")
                }
            })
        }
        val voiceState=findViewById<TextView>(R.id.voice_state)
        voice=Narrator(this) { voiceState.text=it }
        findViewById<Switch>(R.id.auto_voice).setOnCheckedChangeListener { _,checked ->
            enabledVoice=checked
            voiceState.visibility=if(checked) View.VISIBLE else View.GONE
            if (!checked) voice.reset()
        }
        if(input.text.isNotBlank()) load()
        timer.post(tick)
    }

    private fun resizeStage() {
        val stage = findViewById<View>(R.id.stage)
        if (stage.width == 0) return
        val h = if (login) (resources.displayMetrics.density*520).toInt() else stage.width*9/16
        if (stage.layoutParams.height != h) stage.layoutParams=stage.layoutParams.apply { height=h }
    }

    private fun showLogin(visible: Boolean) {
        login=visible
        findViewById<View>(R.id.back_to_player).visibility=if (visible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.controls).visibility=if (visible) View.GONE else View.VISIBLE
        findViewById<View>(R.id.empty).visibility=if (visible) View.GONE else View.VISIBLE
        resizeStage()
    }

    private fun load(){
        val text=input.text.toString()
        val id=++generation
        voice.reset()
        showLogin(false)
        clip=null;track=null;seekCount=0
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken,0)
        web.loadUrl("about:blank")
        titleView.text="正在解析分享链接…";caption.text="";playback.text="等待载入"
        val cookie=CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        worker.execute {
            val result=runCatching { Bili.resolve(text) }
            runOnUiThread {
                if(id!=generation)return@runOnUiThread
                result.onFailure { titleView.text=it.message ?: "解析失败" }.onSuccess {
                    findViewById<View>(R.id.empty).visibility=View.GONE
                    clip=it;titleView.text=it.title;caption.text="正在读取字幕…"
                    web.loadUrl("https://player.bilibili.com/player.html?${it.params}&autoplay=0&danmaku=0")
                }
            }
            val item=result.getOrNull() ?: return@execute
            val sub=runCatching { Bili.subtitles(item,cookie) }
            runOnUiThread {
                if(id==generation){
                    track=sub.getOrNull()
                    caption.text=track?.let { "${it.language} · ${it.bounds.size/2} 条" } ?: "字幕不可用 · "+(sub.exceptionOrNull()?.message?.substringBefore('?') ?: "请求失败")
                }
            }
        }
    }

    private fun js(cmd:String, callback: ((String)->Unit)?=null){
        if (login || clip == null) return
        if (!isPlayerPage(web.url)) {
            voice.pause()
            playback.text = "等待 B 站播放器页面，配音尚未同步"
            return
        }
        val id=generation
        web.evaluateJavascript("""(()=>{const v=document.querySelector('video');if(!v)return JSON.stringify({missing:true});
            if(!v.dataset.timeline){v.dataset.timeline='1';v.volume=$volume;v.dataset.jumps='0';
            v.addEventListener('seeked',()=>v.dataset.jumps=String(+v.dataset.jumps+1))}
            $cmd;
            return JSON.stringify({t:v.currentTime,error:v.paused?v.dataset.playError:'',p:v.paused||v.ended||v.seeking||v.readyState<3,r:v.playbackRate,n:+v.dataset.jumps,a:v.muted?0:v.volume})
        })()"""){ if(id==generation && it!="null")callback?.invoke(it) }
    }
    private val tick=object:Runnable{
        override fun run(){
            if (foreground) js(""){ raw ->
                if (!foreground) return@js
                val s=JSONTokener(raw).nextValue() as? String ?: return@js
                val data=JSONObject(s)
                if (data.optBoolean("missing")) {
                    playback.text = "等待视频加载，配音尚未同步"
                    voice.pause()
                    return@js
                }
                val time=(data.getDouble("t")*1000).toLong()
                seekCount=data.getInt("n")
                val phase = when {
                    data.optString("error").isNotEmpty() -> "请点视频画面播放"
                    data.getBoolean("p") -> "暂停"
                    else -> "播放"
                }
                playback.text="$phase · ${time/1000} 秒 · 跳转 $seekCount 次 · 实际音量 ${(100*data.getDouble("a")).toInt()}%"
                track?.let {
                    val i=active(it.bounds,time)
                    if (enabledVoice) voice.sync(it,i,time,!data.getBoolean("p"),seekCount,data.getDouble("r"))
                    val pos=if(i<0)"间隔" else "第 ${i+1} 条"
                    caption.text="${it.language} · 共 ${it.bounds.size/2} 条 · $pos"
                }
            }
            timer.postDelayed(this,100)
        }
    }
    override fun onResume() {
        super.onResume()
        foreground=true
    }

    override fun onPause() {
        foreground=false
        voice.pause()
        super.onPause()
    }

    override fun onDestroy(){
        voice.close()
        generation++;timer.removeCallbacksAndMessages(null);worker.shutdownNow()
        web.stopLoading();web.destroy();super.onDestroy()
    }
}

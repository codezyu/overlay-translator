package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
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
    private external fun active(bounds: LongArray,time: Long): Int

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        System.loadLibrary("timeline")
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setBackgroundColor(Color.rgb(241,245,249)) }
        fun dp(n:Int)=(resources.displayMetrics.density*n).toInt()
        root.setPadding(dp(14),dp(12),dp(14),dp(18))
        val scroll=ScrollView(this).apply { addView(root) }
        scroll.setOnApplyWindowInsetsListener { v,i ->
            @Suppress("DEPRECATION")
            v.setPadding(0,i.systemWindowInsetTop,0,i.systemWindowInsetBottom)
            i
        }
        setContentView(scroll)
        fun label(s:String,size:Float=15f)=TextView(this).apply {
            text=s;textSize=size;setTextColor(Color.rgb(25,45,74));setPadding(0,dp(6),0,dp(6));root.addView(this)
        }
        fun row()=LinearLayout(this).also { root.addView(it) }
        fun LinearLayout.action(s:String,click:()->Unit) {
            addView(Button(this@MainActivity).apply { text=s;isAllCaps=false;setOnClickListener { click() } }, LinearLayout.LayoutParams(0,-2,1f))
        }
        label("同传   /   播放验证",23f)
        input=EditText(this).apply {
            hint="粘贴 B 站链接或 BV 号";setSingleLine()
            setText(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty());root.addView(this)
        }
        row().apply {
            action("载入"){ load() }
            action("TED 示例"){ input.setText("https://b23.tv/NvwAroa");load() }
            action("登录 B站"){
                generation++;login=true;track=null
                titleView.text="在 B 站页面登录，完成后点下方返回"
                web.layoutParams=web.layoutParams.apply { height=dp(520) }
                web.loadUrl("https://passport.bilibili.com/login")
            }
        }
        titleView=label("从 B 站分享视频到本应用，或点击示例")
        web=WebView(this).apply {
            settings.javaScriptEnabled=true
            settings.domStorageEnabled=true
            settings.allowFileAccess=false
            settings.allowContentAccess=false
            webViewClient=object: WebViewClient(){
                override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean {
                    val host=request.url.host.orEmpty()
                    return request.url.scheme!="https" || !(host=="bilibili.com" || host.endsWith(".bilibili.com"))
                }
            }
            root.addView(this,-1,dp(237))
        }
        row().action("登录完成 / 返回播放器"){
            CookieManager.getInstance().flush()
            if(input.text.isNotBlank()) load() else {login=false;web.loadUrl("about:blank");titleView.text="请选择视频"}
        }
        row().apply {
            action("播放"){ js("v.play().catch(()=>{})") }
            action("暂停"){ js("v.pause()") }
            action("+30 秒"){ js("v.currentTime=Math.min(v.duration,v.currentTime+30)") }
        }
        val vol=label("原声音量 20%")
        root.addView(SeekBar(this).apply {
            max=100;progress=20
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                override fun onStartTrackingTouch(s:SeekBar){}
                override fun onStopTrackingTouch(s:SeekBar){}
                override fun onProgressChanged(s:SeekBar,i:Int,user:Boolean){
                    volume=i/100.0;vol.text="原声音量 $i%";js("v.volume=$volume;v.muted=${i==0}")
                }
            })
        })
        playback=label("等待播放")
        caption=label("字幕时间轴尚未加载")
        label("本版仅验证播放和字幕定位。拖动播放器进度条可查看跳转次数。",13f)
        if(input.text.isNotBlank()) load()
        timer.post(tick)
    }

    private fun load(){
        val text=input.text.toString()
        val id=++generation
        login=false;clip=null;track=null;seekCount=0
        web.layoutParams=web.layoutParams.apply { height=(resources.displayMetrics.density*237).toInt() }
        web.loadUrl("about:blank")
        titleView.text="正在解析分享链接…";caption.text="";playback.text="等待载入"
        val cookie=CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        worker.execute {
            val result=runCatching { Bili.resolve(text) }
            runOnUiThread {
                if(id!=generation)return@runOnUiThread
                result.onFailure { titleView.text=it.message ?: "解析失败" }.onSuccess {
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
        if(login || clip==null || web.url?.startsWith("https://player.bilibili.com/player.html?")!=true)return
        val id=generation
        web.evaluateJavascript("""(()=>{const v=document.querySelector('video');if(!v)return null;
            if(!v.dataset.timeline){v.dataset.timeline='1';v.volume=$volume;v.dataset.jumps='0';
            v.addEventListener('seeked',()=>v.dataset.jumps=String(+v.dataset.jumps+1))}
            $cmd;
            return JSON.stringify({t:v.currentTime,p:v.paused,n:+v.dataset.jumps,a:v.muted?0:v.volume})
        })()"""){ if(id==generation && it!="null")callback?.invoke(it) }
    }
    private val tick=object:Runnable{
        override fun run(){
            js(""){ raw ->
                val s=JSONTokener(raw).nextValue() as? String ?: return@js
                val data=JSONObject(s)
                val time=(data.getDouble("t")*1000).toLong()
                seekCount=data.getInt("n")
                val phase=if(data.getBoolean("p"))"暂停" else "播放"
                playback.text="$phase · ${time/1000} 秒 · 跳转 $seekCount 次 · 实际音量 ${(100*data.getDouble("a")).toInt()}%"
                track?.let {
                    val i=active(it.bounds,time)
                    val pos=if(i<0)"间隔" else "第 ${i+1} 条"
                    caption.text="${it.language} · 共 ${it.bounds.size/2} 条 · $pos"
                }
            }
            timer.postDelayed(this,300)
        }
    }
    override fun onDestroy(){
        generation++;timer.removeCallbacksAndMessages(null);worker.shutdownNow()
        web.stopLoading();web.destroy();super.onDestroy()
    }
}

package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.view.inputmethod.EditorInfo
import android.text.format.DateFormat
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
    private var selectedVoice = VoiceChoice()
    private var voicePicker: VoicePicker? = null
    private var foreground = false
    private var serviceActive = false
    private var lastStartFailed = 0L
    private val playbackState = BackgroundSession()
    private val catchUp = CatchUp()
    private lateinit var subtitleScroll: ScrollView
    private lateinit var subtitleList: LinearLayout
    private var subtitleTrack: Track? = null
    private var subtitleFirst = 0
    private var subtitleFocus = -1
    private val subtitleRows = mutableListOf<TextView>()
    private lateinit var multiSpeaker: MultiSpeakerEngine
    private var multiDialog: MultiSpeakerDialog? = null
    private lateinit var multiButton: Button
    private lateinit var multiState: TextView
    private val multiListener: (MultiSpeakerState) -> Unit = { onMultiSpeakerState(it) }
    private var scrollTarget: Pair<Int, Boolean>? = null
    private val subtitlePreDraw = ViewTreeObserver.OnPreDrawListener {
        val pending = scrollTarget
        scrollTarget = null
        if (pending != null) {
            val row = subtitleRows.getOrNull(pending.first)
            if (row != null && row.parent === subtitleList) {
                val maxScroll = (subtitleList.height - subtitleScroll.height).coerceAtLeast(0)
                val target = (row.top + row.height / 2 - subtitleScroll.height / 2).coerceIn(0, maxScroll)
                if (pending.second) subtitleScroll.smoothScrollTo(0, target) else subtitleScroll.scrollTo(0, target)
            }
        }
        true
    }
    private var commandVersion = 0
    private val serviceIntent by lazy { Intent(this,PlaybackService::class.java) }
    private val history by lazy { VideoHistory(this) }
    private val onPlaybackToggle: (Boolean) -> Unit = { resume ->
        if (!isFinishing && !isDestroyed) {
            cancelHold()
            if (resume) {
                playbackState.notificationResumed()
                js(PLAY_VIDEO)
            } else {
                playbackState.notificationPaused()
                voice.pause()
                js("delete v.dataset.hold;v.pause()")
            }
            if (serviceActive) PlaybackService.setPlaying(!playbackState.userPaused)
        }
    }

    private fun backgroundPlayback(active: Boolean) {
        if (active == serviceActive) return
        if (active) {
            val now = SystemClock.elapsedRealtime()
            if (lastStartFailed != 0L && now - lastStartFailed < 1000) return
            try {
                PlaybackService.setPlaying(!playbackState.userPaused)
                startForegroundService(serviceIntent)
                serviceActive = true
                lastStartFailed = 0L
            } catch (_: RuntimeException) {
                // Android 12+ 后台不允许新起前台服务：放弃本次后台会话，避免反复拉起。
                serviceActive = false
                lastStartFailed = now
                if (!foreground) {
                    playbackState.abandonBackground()
                    voice.pause()
                }
            }
        } else {
            stopService(serviceIntent)
            serviceActive = false
        }
    }

    private fun cancelHold() {
        commandVersion++
        catchUp.cancel()
    }

    private fun resetSession() {
        cancelHold()
        playbackState.reset()
        clearSubtitles()
        backgroundPlayback(false)
        voice.reset()
        if (::multiSpeaker.isInitialized) multiSpeaker.reset()
    }

    private fun onMultiSpeakerState(state: MultiSpeakerState) {
        applySpeakerPlan()
        if (!::multiState.isInitialized) return
        multiState.text = multiStateText(state)
        multiButton.text = if (state.speakers.isNotEmpty()) "多人配音 · ${state.speakers.size} 位说话人" else "多人配音"
    }

    private fun multiStateText(state: MultiSpeakerState): String {
        val parts = ArrayList<String>()
        parts.add(state.status)
        if (state.progress != null && state.status.startsWith("正在")) parts.set(0, "${state.status} ${state.progress}%")
        if (state.speakers.isNotEmpty()) {
            val names = state.speakers.take(4).joinToString("、") { "说话人${it.id + 1}(${it.lineCount}句)" }
            parts.add(names + if (state.speakers.size > 4) " 等" else "")
        }
        return parts.joinToString(" · ")
    }

    private fun applySpeakerPlan() {
        if (!::voice.isInitialized) return
        val t = track
        if (t == null || !::multiSpeaker.isInitialized) {
            voice.setSpeakerPlan(null, null, emptyMap())
            return
        }
        val plan = multiSpeaker.plan()
        voice.setSpeakerPlan(t, plan.speakerIds, plan.sids)
    }

    private fun clearSubtitles() {
        subtitleTrack = null
        subtitleFirst = 0
        subtitleFocus = -1
        scrollTarget = null
        subtitleRows.clear()
        if (::subtitleList.isInitialized) {
            subtitleList.removeAllViews()
            subtitleScroll.visibility = View.GONE
        }
    }

    private fun applySubtitleHighlight() {
        for ((pos, row) in subtitleRows.withIndex()) {
            val on = subtitleFirst + pos == subtitleFocus
            row.setTextColor(if (on) 0xFF6DE3C5.toInt() else 0xFFB3C0D4.toInt())
            row.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun requestSubtitleScroll(highlight: Int, smooth: Boolean) {
        val pos = highlight - subtitleFirst
        if (highlight < 0 || pos !in subtitleRows.indices) {
            scrollTarget = null
            return
        }
        scrollTarget = pos to smooth
        subtitleScroll.invalidate()
    }

    // 只渲染当前朗读行附近的一段字幕；行号没变时不重建、不重绘。
    private fun updateSubtitles(track: Track, activeLine: Int) {
        val count = track.lines.size
        if (count == 0) {
            if (subtitleTrack !== track) {
                clearSubtitles()
                subtitleTrack = track
            }
            return
        }
        val highlight = if (activeLine in 0 until count) activeLine else subtitleFocus
        val focus = if (highlight >= 0) highlight else 0
        val rebuild = subtitleTrack !== track || subtitleRows.isEmpty() ||
            focus < subtitleFirst || focus >= subtitleFirst + subtitleRows.size
        if (rebuild) {
            val range = subtitleWindow(focus, count)
            subtitleTrack = track
            subtitleFirst = range.first
            subtitleRows.clear()
            subtitleList.removeAllViews()
            val pad = (6 * resources.displayMetrics.density).toInt()
            for (idx in range) {
                val row = TextView(this).apply {
                    text = track.lines[idx].ifBlank { "…" }
                    textSize = 15f
                    setLineSpacing(0f, 1.15f)
                    setPadding(0, pad, 0, pad)
                }
                subtitleList.addView(row, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                subtitleRows.add(row)
            }
            subtitleFocus = highlight
            applySubtitleHighlight()
            subtitleScroll.visibility = View.VISIBLE
            requestSubtitleScroll(highlight, smooth = false)
        } else if (highlight != subtitleFocus) {
            subtitleFocus = highlight
            applySubtitleHighlight()
            requestSubtitleScroll(highlight, smooth = true)
        }
    }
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
        subtitleScroll = findViewById(R.id.subtitle_scroll)
        subtitleList = findViewById(R.id.subtitle_list)
        multiButton = findViewById(R.id.multi_speaker)
        multiState = findViewById(R.id.multi_state)
        subtitleScroll.viewTreeObserver.addOnPreDrawListener(subtitlePreDraw)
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
        action(R.id.history) { showHistory() }
        action(R.id.packs) { showVoicePacks() }
        action(R.id.login) {
            resetSession()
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
            refreshLoginState()
            if (input.text.isNotBlank()) load() else {
                showLogin(false)
                web.loadUrl("about:blank")
                titleView.text="请选择视频"
            }
        }
        action(R.id.play) {
            cancelHold()
            playbackState.userPlayedInApp()
            js(PLAY_VIDEO)
        }
        action(R.id.pause) {
            cancelHold()
            playbackState.userPausedInApp()
            voice.pause()
            js("delete v.dataset.hold;v.pause()")
        }
        action(R.id.forward) { cancelHold();voice.pause();js("delete v.dataset.hold;v.currentTime=Math.min(v.duration,v.currentTime+30)") }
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
        val voiceButton = findViewById<Button>(R.id.voice_options)
        multiSpeaker = MultiSpeakerEngine(this)
        multiSpeaker.addListener(multiListener)
        voice = Narrator(this, { choice ->
            selectedVoice = choice
            val packId = localPackId(choice.engine)
            val label = if (packId != null) {
                val pack = VoicePackCatalog.byId(packId)
                val sid = choice.name?.toIntOrNull() ?: 0
                val title = pack?.title ?: packId
                val detail = pack?.voiceLabel(sid)
                    ?: if ((pack?.speakers ?: 1) > 1) "说话人 ${sid + 1}" else null
                if (detail != null) "$title · $detail" else title
            } else choice.name ?: "默认中文"
            voiceButton.text = "音色与试听  ·  $label"
            multiSpeaker.setVoice(choice)
            applySpeakerPlan()
        }) { voiceState.text = it }
        multiSpeaker.setVoice(selectedVoice)
        action(R.id.voice_options) { chooseVoice() }
        multiButton.setOnClickListener {
            if (multiDialog == null) {
                multiDialog = MultiSpeakerDialog(this, multiSpeaker) { multiDialog = null }.also { it.show() }
            }
        }
        findViewById<Switch>(R.id.auto_voice).setOnCheckedChangeListener { _,checked ->
            enabledVoice=checked
            multiSpeaker.setAutoVoice(checked)
            voiceState.visibility=if(checked) View.VISIBLE else View.GONE
            if (!checked) {
                voice.reset()
                applySpeakerPlan()
                if (catchUp.holding) resumeHeldVideo()
                cancelHold()
            }
        }
        PlaybackBridge.toggle = onPlaybackToggle
        if(input.text.isNotBlank()) load()
        timer.post(tick)
    }

    private fun showHistory() {
        val entries = history.list()
        if (entries.isEmpty()) {
            Toast.makeText(this, "暂无历史视频", Toast.LENGTH_SHORT).show()
            return
        }
        val format = DateFormat.getDateFormat(this)
        val timeFormat = DateFormat.getTimeFormat(this)
        val labels = Array<CharSequence>(entries.size) { i ->
            val entry = entries[i]
            val whenText = if (entry.time > 0) " · " + format.format(java.util.Date(entry.time)) + " " + timeFormat.format(java.util.Date(entry.time)) else ""
            "${entry.title.ifBlank { entry.bvid }}$whenText\n${entry.input}"
        }
        AlertDialog.Builder(this)
            .setTitle("历史视频")
            .setItems(labels) { _, which ->
                input.setText(entries[which].input)
                load()
            }
            .setNeutralButton("清空") { _, _ -> history.clear() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showVoicePacks() {
        VoicePackDialog(this) { pack, sid ->
            voice.useLocal(pack, sid)
        }.show()
    }

    private fun chooseVoice() {
        val session = generation
        commandVersion++
        voice.pause()
        js("if (!v.paused) { v.dataset.preview='1'; v.pause() }")
        val picker = VoicePicker(this, selectedVoice, { choice, speech ->
            voice.use(choice, speech)
        }, { pack, sid ->
            voice.useLocal(pack, sid)
        }) {
            voicePicker = null
            if (session == generation && !isFinishing && !isDestroyed) {
                js("""if (v.dataset.preview) {
                    delete v.dataset.preview;
                    if (v.paused && !v.ended) v.play().catch(e=>v.dataset.playError=e.name)
                }""")
            }
        }
        voicePicker = picker
        picker.show()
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
        voicePicker?.dismiss()
        resetSession()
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
                    history.record(text, it)
                    findViewById<View>(R.id.empty).visibility=View.GONE
                    clip=it;titleView.text=it.title;caption.text="正在读取字幕…"
                    web.loadUrl("https://player.bilibili.com/player.html?${it.params}&autoplay=0&danmaku=0")
                }
            }
            val item=result.getOrNull() ?: return@execute
            val sub=runCatching { Bili.subtitles(item,cookie) }
            runOnUiThread {
                if(id==generation){
                    val newTrack = sub.getOrNull()
                    track = newTrack
                    caption.text=track?.let { "${it.language} · ${it.bounds.size/2} 条" } ?: "字幕不可用 · "+(sub.exceptionOrNull()?.message?.substringBefore('?') ?: "请求失败")
                    val loadedClip = clip
                    if (newTrack != null && loadedClip != null) {
                        multiSpeaker.setTrack(loadedClip, cookie, newTrack)
                        applySpeakerPlan()
                    }
                }
            }
        }
    }

    private fun resumeHeldVideo() {
        js("""if(v.dataset.hold && v.paused && !v.seeking && !v.ended){
            delete v.dataset.hold;v.play().catch(e=>v.dataset.playError=e.name)
        }""")
    }

    private fun js(cmd:String, callback: ((String)->Unit)?=null){
        if (login || clip == null) return
        if (!isPlayerPage(web.url)) {
            backgroundPlayback(false)
            voice.pause()
            playback.text = "等待 B 站播放器页面，配音尚未同步"
            return
        }
        val id=generation
        val version=commandVersion
        web.evaluateJavascript("""(()=>{
            if(!window.__interpVisible){window.__interpVisible=1;
                try{Object.defineProperty(document,'hidden',{configurable:true,get:()=>false})}catch(e){}
                try{Object.defineProperty(document,'visibilityState',{configurable:true,get:()=>'visible'})}catch(e){}
                try{Object.defineProperty(document,'webkitHidden',{configurable:true,get:()=>false});
                    Object.defineProperty(document,'webkitVisibilityState',{configurable:true,get:()=>'visible'})}catch(e){}
                try{const stop=e=>e.stopImmediatePropagation();
                    document.addEventListener('visibilitychange',stop,true);
                    document.addEventListener('webkitvisibilitychange',stop,true)}catch(e){}
            }
            const v=document.querySelector('video');if(!v)return JSON.stringify({missing:true});
            v.dataset.targetVolume=String($volume);
            if(Math.abs(v.volume-$volume)>0.001||v.muted!==($volume<=0)){v.volume=$volume;v.muted=($volume<=0)}
            if(!v.dataset.timeline){v.dataset.timeline='1';v.dataset.jumps='0';
            const syncVol=()=>{const t=+v.dataset.targetVolume;
                if(!isNaN(t)&&(Math.abs(v.volume-t)>0.001||v.muted!==(t<=0))){v.volume=t;v.muted=(t<=0)}};
            v.addEventListener('play',()=>{delete v.dataset.hold;delete v.dataset.playError;syncVol()});
            v.addEventListener('volumechange',syncVol);
            for(const event of ['seeking','ended'])v.addEventListener(event,()=>delete v.dataset.hold);
            v.addEventListener('seeked',()=>{v.dataset.jumps=String(+v.dataset.jumps+1);syncVol()})}
            $cmd;
            return JSON.stringify({t:v.currentTime,held:!!v.dataset.hold&&v.paused,ended:v.ended,paused:v.paused,error:v.paused?v.dataset.playError:'',p:v.paused||v.ended||v.seeking||v.readyState<3,r:v.playbackRate,n:+v.dataset.jumps,a:v.muted?0:v.volume,d:Number.isFinite(v.duration)?v.duration:0})
        })()"""){ if(id==generation && version==commandVersion && it!="null")callback?.invoke(it) }
    }
    private val tick=object:Runnable{
        override fun run(){
            if (voicePicker == null && (foreground || serviceActive)) js(""){ raw ->
                val s=JSONTokener(raw).nextValue() as? String ?: return@js
                val data=JSONObject(s)
                if (data.optBoolean("missing")) {
                    playbackState.abandonBackground()
                    backgroundPlayback(false)
                    playback.text = "等待视频加载，配音尚未同步"
                    voice.pause()
                    return@js
                }
                val time=(data.getDouble("t")*1000).toLong()
                seekCount=data.getInt("n")
                val ended = data.getBoolean("ended")
                val held = data.getBoolean("held") && catchUp.holding
                val running = !data.getBoolean("p")
                val phase = when {
                    held -> "等待配音"
                    ended -> "已结束"
                    data.optString("error").isNotEmpty() -> "请点视频画面播放"
                    data.getBoolean("p") -> "暂停"
                    else -> "播放"
                }
                playback.text="$phase · ${time/1000} 秒 · 跳转 $seekCount 次 · 实际音量 ${(100*data.getDouble("a")).toInt()}%"
                val rawDuration = data.optDouble("d", 0.0)
                val durationMs = if (rawDuration.isFinite() && rawDuration > 0.0) (rawDuration * 1000).toLong() else 0L
                track?.let {
                    multiSpeaker.onTick(time, durationMs, seekCount, ended, enabledVoice)
                    val i=active(it.bounds,time)
                    if (enabledVoice) {
                        voice.sync(it,i,time,running || held,seekCount,data.getDouble("r"),ended)
                        when (catchUp.update(voice.lag(),running,held)) {
                            VideoAction.HOLD -> {
                                commandVersion++
                                js("if(!v.paused && !v.seeking && !v.ended){v.dataset.hold='1';v.pause()}")
                            }
                            VideoAction.RESUME -> {
                                commandVersion++
                                resumeHeldVideo()
                            }
                            VideoAction.NONE -> Unit
                        }
                    }
                    val pos=if(i<0)"间隔" else "第 ${i+1} 条"
                    val speaker = multiSpeaker.speakerAt(i)
                    caption.text="${it.language} · 共 ${it.bounds.size/2} 条 · $pos" +
                        if (speaker >= 0) " · 说话人 ${speaker + 1}" else ""
                    updateSubtitles(it, i)
                }
                val decision = playbackState.tick(
                    paused = data.getBoolean("paused"),
                    held = held,
                    ended = ended,
                    voiceFinishing = ended && enabledVoice && voice.finishing(time),
                    playError = data.optString("error"),
                    now = SystemClock.elapsedRealtime()
                )
                if (decision.pauseVoice) voice.pause()
                backgroundPlayback(decision.serviceWanted)
                if (serviceActive) PlaybackService.setPlaying(!playbackState.userPaused)
                if (decision.playVideo) js(PLAY_VIDEO)
            }
            timer.postDelayed(this,100)
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                input.setText(it)
                load()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground=true
        playbackState.enterForeground()
        refreshLoginState()
    }

    private fun refreshLoginState() {
        val cookie = CookieManager.getInstance().getCookie("https://www.bilibili.com")
        val logged = cookie?.split(';')?.any {
            val item = it.trim()
            item.startsWith("SESSDATA=") && item.substringAfter('=').isNotBlank()
        } == true
        findViewById<Button>(R.id.login).text = if (logged) "已登录 B 站" else "登录 B 站"
    }

    override fun onPause() {
        foreground=false
        playbackState.leaveForeground()
        CookieManager.getInstance().flush()
        multiDialog?.onActivityPause()
        if (voicePicker != null) {
            // 试听面板打开时视频已被暂停，离开前台不应保留后台服务。
            voicePicker?.stopPreview()
            playbackState.abandonBackground()
            backgroundPlayback(false)
            voice.pause()
        } else if (!serviceActive) voice.pause()
        super.onPause()
    }

    override fun onDestroy(){
        if (PlaybackBridge.toggle === onPlaybackToggle) PlaybackBridge.toggle = null
        subtitleScroll.viewTreeObserver.removeOnPreDrawListener(subtitlePreDraw)
        clearSubtitles()
        backgroundPlayback(false)
        playbackState.reset()
        generation++
        multiDialog?.dismiss()
        multiDialog = null
        voicePicker?.dismiss()
        if (::multiSpeaker.isInitialized) {
            multiSpeaker.removeListener(multiListener)
            multiSpeaker.close()
        }
        voice.close()
        timer.removeCallbacksAndMessages(null);worker.shutdownNow()
        web.stopLoading();web.destroy();super.onDestroy()
    }

    private companion object {
        const val PLAY_VIDEO = "delete v.dataset.hold;v.dataset.playError='';v.play().catch(e=>v.dataset.playError=e.name)"
    }
}

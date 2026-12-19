package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.view.inputmethod.EditorInfo
import android.text.TextWatcher
import android.text.Editable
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
    @Volatile private var generation = 0
    @Volatile private var analysisRate = 1.0
    @Volatile private var analysisPosition = 0L
    private val settingsStore by lazy { DubbingPreferences(this) }
    private val playerPrefs by lazy { getSharedPreferences("narration",MODE_PRIVATE) }
    private var options = DubbingOptions()
    private var currentOptions = options
    private var script: ScriptTimeline? = null
    private var scriptWaiting = false
    private var allowOriginal = false
    private var analysisCookie: String? = null
    private var speakerStarted = false
    private val analysisWorker = Executors.newSingleThreadExecutor()
    private val analysisState by lazy { findViewById<TextView>(R.id.analysis_state) }

    private var clip: Clip? = null
    private var track: Track? = null
    private var login = false
    private var opening = false
    private var openedLink = ""
    private var failedLink = ""
    private var reloadNeeded = false
    private var pauseAction = false

    private fun updateOpenButton() {
        val link = input.text.toString().trim()
        val state = openState(link, opening, openedLink, failedLink, reloadNeeded)
        findViewById<Button>(R.id.load).apply {
            text = state.label
            isEnabled = state.enabled
        }
    }

    private fun updateSummary() {
        val directory = runCatching { settingsStore.directory() }.getOrElse { ServiceDirectory(emptyList()) }
        findViewById<TextView>(R.id.service_summary).text = buildList {
            if (directory.texts.isNotEmpty()) add("文本 ${directory.texts.size}")
            if (directory.asr.isNotEmpty()) add("语音识别 ${directory.asr.size}")
            if (directory.voices.isNotEmpty()) add("云端配音 ${directory.voices.size}")
        }.joinToString("   ·   ").ifEmpty {
            if (directory.entries.isEmpty()) "添加和管理服务账号" else "请补全服务配置"
        }
        val translation = directory.texts.find { it.id == options.routes.translation }?.name ?: options.service.label
        val recognition = when (options.recognition) {
            Recognition.OFF -> "只读字幕"
            Recognition.SENSE -> "SenseVoice 识别"
            Recognition.WHISPER -> "Whisper 识别"
            Recognition.CLOUD -> "阿里云识别"
        }
        val base = when (options.service) {
            TextService.OFF -> if (options.recognition == Recognition.OFF)
                "当前只读中文字幕。外语或无字幕视频请在这里设置。" else "$recognition · 不翻译"
            else -> "$recognition · $translation 翻译"
        }
        findViewById<TextView>(R.id.setup_summary).text = if (!options.analyzing) base else
            base + "\n" + listOfNotNull(
                if (options.split != AnalysisMode.OFF) "断句 · ${options.split.label}" else null,
                if (options.tone == AnalysisMode.GO) "语气 · ${options.tone.label}" else null
            ).joinToString("　")
    }

    private fun mediaVisible(visible: Boolean) {
        findViewById<View>(R.id.stage).visibility = if (visible || login) View.VISIBLE else View.GONE
        findViewById<View>(R.id.media_controls).visibility = if (visible && !login) View.VISIBLE else View.GONE
        findViewById<View>(R.id.empty).visibility = if (!visible && !login) View.VISIBLE else View.GONE
        titleView.visibility = if (visible || login) View.VISIBLE else View.GONE
        if (!visible) findViewById<View>(R.id.original_video).visibility = View.GONE
    }
    @Volatile private var seekCount = 0
    private var originalVolume = 0.2
    private var playbackGain = 1f
    private val volume get() = originalVolume * playbackGain
    private val volumeControl by lazy {
        PlaybackVolume(applicationContext) { value ->
            playbackGain = value
            voice.setGain(value)
            if (backgroundAudio.active) backgroundAudio.setVolume(volume)
            else if (value == NotificationGain.REDUCED && !isDestroyed) js("")
        }
    }
    private val videoHealth = VideoHealth()
    private lateinit var voice: Narrator
    @Volatile private var enabledVoice = true
    private var selectedVoice = VoiceChoice()
    private var voicePicker: VoicePicker? = null
    private var foreground = false
    private var serviceActive = false
    private var lastStartFailed = 0L
    private val playbackState = BackgroundSession()
    private val backgroundAudio by lazy { BackgroundAudio(applicationContext,worker) }
    private var videoMs = 0L
    private var videoRate = 1.0
    private val catchUp = CatchUp()
    private lateinit var subtitleScroll: ScrollView
    private lateinit var subtitleList: LinearLayout
    private var subtitleTrack: Track? = null
    private var subtitleFirst = 0
    private var subtitleFocus = -1
    private var owners = IntArray(0)
    private var displaySpeakers: IntArray? = null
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
            val row = subtitleList.getChildAt(pending.first)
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
    private var resumePoint = ResumePoint(0)
    private var mediaEnded = false
    private fun saveTime(force: Boolean = true, seeked: Boolean = false) {
        val item = clip ?: return
        resumePoint.update(videoMs,mediaEnded,force,seeked)?.let { history.save(item,it) }
    }

    private val onPlaybackToggle: (Boolean) -> Unit = { resume ->
        if (!isFinishing && !isDestroyed) {
            cancelHold()
            if (resume) {
                playbackState.notificationResumed()
                if (!backgroundAudio.active) js(PLAY_VIDEO)
            } else {
                scriptWaiting = false
                playbackState.notificationPaused()
                backgroundAudio.play(false)
                if (backgroundAudio.ready) videoMs = backgroundAudio.position
                saveTime()
                voice.pause()
                js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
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
                volumeControl.listen(true)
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
            volumeControl.listen(false)
        }
    }

    private fun cancelHold() {
        commandVersion++
        catchUp.cancel()
    }

    private fun resetSession() {
        saveTime()
        resumePoint = ResumePoint(0)
        mediaEnded = false
        backgroundAudio.close()
        videoMs = 0L
        videoRate = 1.0
        cancelHold()
        script = null
        analysisPosition = 0
        allowOriginal = false
        scriptWaiting = false
        speakerStarted = false
        analysisCookie = null
        analysisState.text = ""
        playbackState.reset()
        clearSubtitles()
        backgroundPlayback(false)
        voice.reset()
        if (::multiSpeaker.isInitialized) multiSpeaker.reset()
    }

    private fun onMultiSpeakerState(state: MultiSpeakerState) {
        applySpeakerPlan()
        refreshMarks()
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
        displaySpeakers = plan.speakerIds
        voice.setSpeakerPlan(t, plan.speakerIds, plan.voices)
    }

    private fun clearSubtitles() {
        subtitleTrack = null
        displaySpeakers = null
        subtitleFirst = 0
        subtitleFocus = -1
        scrollTarget = null
        subtitleRows.clear()
        if (::subtitleList.isInitialized) {
            subtitleList.removeAllViews()
            subtitleScroll.visibility = View.GONE
        }
    }

    private fun refreshMarks() {
        val t = subtitleTrack ?: return
        if (t !== track || subtitleRows.isEmpty()) return
        val old = owners
        owners = IntArray(subtitleRows.size)
        var through = -1
        for (pos in subtitleRows.indices) {
            val i = subtitleFirst + pos
            val group = subtitleList.getChildAt(pos)
            if (i <= through) {
                owners[pos] = owners[pos-1]
                group.visibility = View.GONE
                continue
            }
            group.visibility = View.VISIBLE
            owners[pos] = pos
            val marked = multiSpeaker.marked(t,i)
            var end = minOf(t.sentenceEnd(i,displaySpeakers),subtitleFirst+subtitleRows.lastIndex)
            for (n in i+1..end) if (multiSpeaker.marked(t,n) != marked) { end = n-1; break }
            through = end
            val text = (i..end).joinToString("") { t.lines[it] }.ifBlank { "…" }
            if (subtitleRows[pos].text.toString() != text) subtitleRows[pos].text = text
            val button = (subtitleList.getChildAt(pos) as LinearLayout).getChildAt(1) as TextView
            val id = multiSpeaker.speakerAt(i)
            button.visibility = if (id >= 0 && multiSpeaker.config.max > 1) View.VISIBLE else View.GONE
            if (button.visibility != View.VISIBLE) continue
            val label = multiSpeaker.speakerLabel(id)
            val styleKey = Triple(id,marked,label to end)
            if (button.tag == styleKey) continue
            button.tag = styleKey
            button.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 12f * resources.displayMetrics.density
                setColor(if (marked) 0xFF1B423E.toInt() else 0xFF263247.toInt())
            }
            button.text = label.take(6) + "\n" + if (marked) "↶ 撤销" else "错了"
            button.contentDescription = if (marked) "撤销角色纠正，$label" else "说话人不是$label，纠正角色"
            button.setTextColor(if (marked) 0xFF6DE3C5.toInt() else 0xFFB9CBE4.toInt())
            button.setOnClickListener {
                val choices = multiSpeaker.alternatives(id)
                when {
                    marked -> multiSpeaker.correct(t,i,end,id,null)
                    choices.size == 1 -> multiSpeaker.correct(t,i,end,id,choices.single())
                    choices.isNotEmpty() -> AlertDialog.Builder(this).setTitle("这句话是谁说的？")
                        .setItems(choices.map { "${it+1} · ${multiSpeaker.speakerLabel(it)}" }.toTypedArray()) { _,n ->
                            multiSpeaker.correct(t,i,end,id,choices[n])
                        }.setNegativeButton("取消",null).show()
                    else -> Toast.makeText(this,"请先在多人配音中设置其他角色",Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (!owners.contentEquals(old)) {
            applySubtitleHighlight()
            requestSubtitleScroll(subtitleFocus,false)
        }
    }

    private fun applySubtitleHighlight() {
        for ((pos, row) in subtitleRows.withIndex()) {
            val on = owners.getOrNull(subtitleFocus-subtitleFirst) == pos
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
        scrollTarget = (owners.getOrNull(pos) ?: pos) to smooth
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
                val group = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                group.addView(row,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
                val mark = TextView(this).apply {
                    gravity = Gravity.CENTER
                    textSize = 12f
                    minHeight = pad*8
                    setPadding(0,0,0,0)
                    isFocusable = true
                    setBackgroundResource(android.R.drawable.list_selector_background)
                }
                group.addView(mark,LinearLayout.LayoutParams(pad*12,LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(pad,pad/2,0,pad/2) })
                subtitleList.addView(group, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                subtitleRows.add(row)
            }
            subtitleFocus = highlight
            refreshMarks()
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
        PersonalVoices.init(this)
        System.loadLibrary("timeline")
        setContentView(R.layout.player)
        options = runCatching { settingsStore.read() }.getOrElse {
            Toast.makeText(this,"无法读取原配置，已停用云端，请重新设置",Toast.LENGTH_LONG).show()
            DubbingOptions()
        }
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
        updateSummary()
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { updateOpenButton() }
        })
        input.setText(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())
        input.setOnEditorActionListener { _,action,_ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                findViewById<Button>(R.id.load).let { if (it.isEnabled) it.performClick() }
                true
            } else false
        }
        fun action(id: Int, click: () -> Unit) {
            findViewById<Button>(id).setOnClickListener { click() }
        }
        action(R.id.service_settings) {
            serviceSettings(settingsStore) {
                options = settingsStore.read()
                updateSummary()
                reloadNeeded = clip != null && currentOptions != options
                updateOpenButton()
                val directory = settingsStore.directory()
                voice.refreshServices(directory)
                multiSpeaker.refreshServices(directory)
                applySpeakerPlan()
                if (reloadNeeded) Toast.makeText(this,"重新打开当前视频后应用新配置",Toast.LENGTH_SHORT).show()
            }
        }
        action(R.id.ai_settings) {
            dubbingSettings(options) {
                if (runCatching { settingsStore.save(it) }.isFailure) {
                    Toast.makeText(this,"保存失败，未应用新配置",Toast.LENGTH_LONG).show()
                    return@dubbingSettings
                }
                options = it
                if (script != null && currentOptions.waitAll != it.waitAll) {
                    currentOptions = currentOptions.copy(waitAll = it.waitAll)
                    allowOriginal = false
                }
                updateSummary()
                reloadNeeded = clip != null && currentOptions != it
                updateOpenButton()
                val feedback = if (reloadNeeded) "设置已保存，点「重新打开」应用到当前视频" else "配音设置已保存"
                Toast.makeText(this,feedback,Toast.LENGTH_SHORT).show()
            }
        }
        action(R.id.original_video) {
            allowOriginal = true
            findViewById<View>(R.id.original_video).visibility = View.GONE
            if (scriptWaiting) js("if(v.dataset.scriptHold){delete v.dataset.scriptHold;v.play().catch(e=>v.dataset.playError=e.name)}")
            scriptWaiting = false
        }
        action(R.id.load) { load() }
        action(R.id.refresh_link) {
            if (openedLink.isNotBlank()) {
                input.setText(openedLink)
                load(refresh=true)
            }
        }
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
            CookieManager.getInstance().setAcceptCookie(true)
            webViewClient=object: WebViewClient(){
                override fun onPageFinished(view: WebView, url: String) {
                    if (login) {
                        CookieManager.getInstance().flush()
                        refreshLoginState()
                    }
                }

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
            if (playerRetry) {
                clip?.let { openPlayer(it,true) }
                return@action
            }
            cancelHold()
            if (pauseAction) {
                scriptWaiting = false
                playbackState.userPausedInApp()
                saveTime()
                voice.pause()
                js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
            } else {
                playbackState.userPlayedInApp(SystemClock.elapsedRealtime())
                backgroundPlayback(true)
                js(PLAY_VIDEO)
            }
        }
        val vol = findViewById<TextView>(R.id.volume_label)
        val down = findViewById<Button>(R.id.volume_down)
        val up = findViewById<Button>(R.id.volume_up)
        val bar = findViewById<SeekBar>(R.id.volume)
        val scale = OriginalVolumeScale
        var percent = playerPrefs.getInt("original-volume", 20).coerceIn(0, 100)
        fun showVolume(value: Int) {
            originalVolume = value / 100.0
            vol.text = "视频原声    $value%"
            if (android.os.Build.VERSION.SDK_INT >= 30) bar.stateDescription = "$value%"
            down.isEnabled = value > 0
            up.isEnabled = value < 100
        }
        bar.max = scale.MAX
        bar.progress = scale.position(percent)
        showVolume(percent)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {
                s.progress = scale.position(percent)
            }
            override fun onProgressChanged(s: SeekBar, i: Int, user: Boolean) {
                val next = scale.percent(i)
                if (next == percent) return
                percent = next
                showVolume(next)
                playerPrefs.edit().putInt("original-volume", next).apply()
                if (backgroundAudio.active) backgroundAudio.setVolume(volume) else js("")
            }
        })
        down.setOnClickListener { bar.progress = scale.position((percent - 1).coerceAtLeast(0)) }
        up.setOnClickListener { bar.progress = scale.position((percent + 1).coerceAtMost(100)) }
        enabledVoice = playerPrefs.getBoolean("auto-narrate",true)
        selectedVoice = savedVoice()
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
                val title = pack?.displayTitle ?: packId
                val detail = pack?.voiceLabel(sid)
                    ?: if ((pack?.speakers ?: 1) > 1) "说话人 ${sid + 1}" else null
                if (detail != null) "$title · $detail" else title
            } else if (CloudProvider.from(choice.engine) != null) {
                RoleVoice(choice.engine.orEmpty(),choice.name?.toIntOrNull() ?: 0).cloudLabel(servicesOrEmpty()) ?: "云端配音"
            } else choice.name ?: "默认中文"
            voiceButton.text = "音色与试听  ·  $label"
            multiSpeaker.setVoice(choice)
            applySpeakerPlan()
        }) { voiceState.text = it }
        multiSpeaker.setVoice(selectedVoice)
        updateVoiceMode()
        if (enabledVoice) voice.restoreVoice()
        action(R.id.personal_library) {
            personalPage(multiSpeaker,{ localPackId(selectedVoice.engine) }) {
                setVoiceEnabled(true)
                voice.useLocal(it,0)
            }
        }
        action(R.id.voice_options) { chooseVoice() }
        multiButton.setOnClickListener {
            if (multiDialog == null) {
                multiDialog = MultiSpeakerDialog(this, multiSpeaker) { multiDialog = null }.also { it.show() }
            }
        }
        PlaybackBridge.toggle = onPlaybackToggle
        if(input.text.isNotBlank()) load()
        timer.post(tick)
        showLastExit()
    }

    private fun showHistory() {
        historyPage(history) { entry ->
            input.setText(entry.input)
            load()
        }
    }

    private fun updateVoiceMode() {
        multiSpeaker.setAutoVoice(enabledVoice)
        findViewById<TextView>(R.id.voice_state).visibility = if (enabledVoice) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.voice_options).text =
            if (enabledVoice) "音色与试听" else "音色与试听  ·  只听原声"
    }

    private fun setVoiceEnabled(enabled: Boolean) {
        if (enabled == enabledVoice) return
        enabledVoice = enabled
        playerPrefs.edit().putBoolean("auto-narrate",enabled).apply()
        updateVoiceMode()
        if (!enabled) {
            voice.disableVoice()
            if (catchUp.holding) resumeHeldVideo()
            cancelHold()
        }
    }

    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == IMPORT_VOICE && resultCode == RESULT_OK) data?.data?.let { uri ->
            importVoice(uri) { if (!isDestroyed) multiSpeaker.refreshPersonal() }
        }
    }

    private fun showVoicePacks() {
        VoicePackDialog(this) { pack, sid ->
            setVoiceEnabled(true)
            voice.useLocal(pack, sid)
        }.show()
    }

    private fun chooseVoice() {
        val session = generation
        commandVersion++
        voice.pause()
        js("if (!v.paused) { v.dataset.preview='1'; v.pause() }")
        val picker = VoicePicker(this, selectedVoice, enabledVoice, { setVoiceEnabled(false) }, { choice, speech ->
            setVoiceEnabled(true)
            voice.use(choice, speech)
        }, { pack, sid ->
            setVoiceEnabled(true)
            voice.useLocal(pack, sid)
        }, { choice ->
            setVoiceEnabled(true)
            voice.useCloud(choice)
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
        opening = false
        openedLink = ""
        failedLink = ""
        mediaVisible(false)
        updateOpenButton()
        resizeStage()
    }

    private fun load(refresh: Boolean = false){
        val text=input.text.toString().trim()
        if (text.isEmpty()) return
        val id=++generation
        val config = options
        currentOptions = config
        voicePicker?.dismiss()
        resetSession()
        showLogin(false)
        clip=null;track=null;seekCount=0
        opening = true
        reloadNeeded = false
        updateOpenButton()
        titleView.visibility = View.VISIBLE
        pauseAction = false
        findViewById<Button>(R.id.play).apply { isEnabled = false; this.text = "播放" }
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken,0)
        playerRetry = false
        web.stopLoading()
        web.loadUrl("about:blank")
        titleView.text="正在解析分享链接…";caption.text="";playback.text="等待载入"
        val cookie=CookieManager.getInstance().getCookie(Bili.api+"/x/player/wbi/v2")
        analysisCookie = cookie
        analysisState.text = "正在读取字幕轨道"
        findViewById<TextView>(R.id.voice_state).text = "等待配音"
        val store = ResolvedVideo(applicationContext)
        timer.postDelayed({
            if (generation == id && opening) {
                generation++
                opening = false
                failedLink = text
                titleView.text = "链接解析超时，请重试"
                updateOpenButton()
            }
        },25000)
        worker.execute resolve@{
            if (id != generation) return@resolve
            val result=runCatching { store.resolve(text,refresh) { id == generation } }
            runOnUiThread {
                if(id!=generation)return@runOnUiThread
                opening = false
                result.onFailure {
                    failedLink = text
                    titleView.text = if (it is java.io.IOException) "无法连接 B 站，请检查网络后重试" else it.message ?: "无法打开，请检查视频链接"
                    updateOpenButton()
                }.onSuccess {
                    openedLink = text
                    reloadNeeded = options != config
                    updateOpenButton()
                    history.record(text, it)
                    resumePoint = ResumePoint(history.position(it.id,it.cid))
                    analysisPosition = resumePoint.pending
                    mediaVisible(true)
                    clip=it;titleView.text=it.title;caption.text="正在读取字幕…"
                    openPlayer(it,true)
                }
            }
            val item=result.getOrNull() ?: return@resolve
            if (id != generation) return@resolve
            fun post(block: () -> Unit) = runOnUiThread { if (id == generation) block() }
            fun originals(cues: List<Cue>) = post {
                if (!speakerStarted) {
                    speakerStarted = true
                    multiSpeaker.setTrack(item,analysisCookie,Track("",longArrayOf(),emptyList()),config)
                }
                multiSpeaker.offerOriginal(cues)
            }
            fun report(e: Exception) {
                post {
                    val reason = when (e) {
                        is org.json.JSONException -> "返回数据格式异常"
                        is java.io.IOException -> "网络或文件读写失败"
                        is IllegalStateException, is AudioException -> e.message?.substringBefore('?')?.take(80)
                        else -> "请检查服务配置或模型文件"
                    }
                    failedLink = text
                    updateOpenButton()
                    analysisState.text = "$reason · 点上方「重试」"
                    if (script?.chinese != null) analysisState.text = "$reason · 继续使用本地中文字幕，可重试"
                    else caption.text = "配音未完成，可继续原视频"
                    allowOriginal = true
                }
            }
            try {
                val source = store.subtitles(item,cookie,refresh) { id == generation }
                if (id != generation) return@resolve
                check(source != null || config.recognition != Recognition.OFF) { "无字幕，请在「字幕与翻译选项」中开启语音识别" }
                val prepared = if (source?.chinese == true) {
                    val turns = chineseTurns(source.track)
                    val local = if (config.split == AnalysisMode.OFF) turns else sentencePlan(turns)
                    val chinese = ChineseScript(local)
                    val initial = chinese.view()
                    turns.groupBy { it.start / WINDOW_MS }.values.forEach { originals(it) }
                    val needsCloud = config.polish || config.split == AnalysisMode.GO || config.tone == AnalysisMode.GO
                    post {
                        if (!config.waitAll || !needsCloud) installTrack(initial)
                        analysisState.text = if (needsCloud) "中文字幕已分句 · 正在分析角色与配音" else "中文字幕已分句 · 无需翻译"
                    }
                    if (!needsCloud) return@resolve
                    chinese to source.copy(track=turns.asChineseTrack())
                } else null
                check(source == null || source.chinese || config.service != TextService.OFF) { "外语字幕需要选择翻译服务" }
                val duration = maxOf(item.durationMs, source?.track?.bounds?.lastOrNull() ?: 0L)
                check(duration > 0) { "无法确定视频时长" }
                val timeline = ScriptTimeline(duration,prepared?.first,config.slotMs(prepared != null))
                post {
                    script = timeline
                    if (prepared == null) {
                        caption.text = "正在准备配音"
                        analysisState.text = "正在准备字幕与配音…"
                    }
                }
                analysisWorker.execute {
                    if (id != generation) return@execute
                    try {
                        DubbingPipeline(applicationContext,item,cookie,config,{ id != generation },
                            { analysisPosition }, { message -> post { analysisState.text = message } },
                            { lines -> if (prepared == null) originals(lines) },
                            { minute, lines -> post { timeline.publish(minute,lines) } },
                            paused = { playbackState.userPaused || config.waitAll },
                            speed = { analysisRate }, seek = { seekCount },
                            audioEnd = { if (enabledVoice && !config.waitAll) voice.preparedUntil else null },
                            audioCost = { if (enabledVoice) voice.synthesisCost else 0.0 }).run(prepared?.second ?: source,duration)
                    } catch (e: Exception) { report(e) }
                }
            } catch (e: Exception) { report(e) }
        }
    }

    private fun installTrack(updated: Track) {
        val item = clip ?: return
        val old = track
        if (old === updated) return
        if (old != null && script?.chinese != null && old.bounds.contentEquals(updated.bounds)) {
            voice.extend(old,updated)
        } else if (old != null && updated.lines.size >= old.lines.size &&
            old.lines.indices.all { old.lines[it] == updated.lines[it] && old.spoken(it) == updated.spoken(it) && old.readings.getOrNull(it) == updated.readings.getOrNull(it) } &&
            old.bounds.indices.all { old.bounds[it] == updated.bounds[it] }) {
            voice.extend(old,updated)
        }
        track = updated
        if (!speakerStarted) {
            speakerStarted = true
            multiSpeaker.setTrack(item,analysisCookie,updated,currentOptions)
        } else multiSpeaker.updateScript(updated)
        applySpeakerPlan()
        caption.text = "${updated.language} · ${updated.lines.size} 条"
    }

    private fun updateScript(time: Long, running: Boolean, ended: Boolean, pausedForScript: Boolean) {
        analysisPosition = time
        val timeline = script ?: return
        val ready = timeline.ready(time) && (!currentOptions.waitAll || timeline.complete || allowOriginal)
        if (ready) timeline.view(time)?.let { installTrack(it) }
        if (pausedForScript && !scriptWaiting) {
            js("delete v.dataset.scriptHold")
            return
        }
        if (!ready && enabledVoice && !allowOriginal && !ended && running) {
            scriptWaiting = true
            js("if(!v.paused && !v.seeking){v.dataset.scriptHold='1';v.pause()}")
        } else if (pausedForScript && (ready || !enabledVoice || allowOriginal)) {
            js("if(v.dataset.scriptHold && v.paused && !v.seeking){delete v.dataset.scriptHold;v.play().catch(e=>v.dataset.playError=e.name)}")
            scriptWaiting = false
        }
        if (!ready) caption.text = if (allowOriginal) "此段配音准备中 · 播放原视频" else "等待配音脚本"
    }

    private fun resumeHeldVideo() {
        js("""if(v.dataset.hold && v.paused && !v.seeking && !v.ended){
            delete v.dataset.hold;v.play().catch(e=>v.dataset.playError=e.name)
        }""")
    }

    private var playerRetry = false
    private var loadStarted = 0L
    private var retried = false
    private fun openPlayer(item:Clip, fresh:Boolean) {
        commandVersion++
        playerRetry = false
        retried = !fresh
        loadStarted = SystemClock.elapsedRealtime()
        if (videoMs > 0 && resumePoint.pending == 0L && !mediaEnded) resumePoint = ResumePoint(videoMs)
        web.stopLoading()
        web.loadUrl("https://player.bilibili.com/player.html?${item.params}&autoplay=0&danmaku=0")
        findViewById<Button>(R.id.play).apply { isEnabled = false; text = "加载中" }
        playback.text = if (fresh) "正在加载 B 站视频" else "正在重试加载视频"
    }

    private fun missingPlayer() {
        val item = clip ?: return
        if (playerRetry || !foreground || login || backgroundAudio.active) return
        val now = SystemClock.elapsedRealtime()
        if (loadStarted == 0L) loadStarted = now
        if (now-loadStarted < 12000L) return
        if (!retried) {
            openPlayer(item,false)
        } else {
            playerRetry = true
            findViewById<Button>(R.id.play).apply { isEnabled = true; text = "重载视频" }
            playback.text = "播放器未载入，点左侧重试"
        }
    }

    private fun js(cmd:String, callback: ((String)->Unit)?=null){
        if (login || clip == null) return
        if (!isPlayerPage(web.url)) {
            backgroundPlayback(false)
            voice.pause()
            missingPlayer()
            return
        }
        val id=generation
        val version=commandVersion
        val resumeSeconds = resumePoint.pending / 1000.0
        val targetVolume = if (backgroundAudio.active) 0.0 else volume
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
            v.dataset.targetVolume=String($targetVolume);
            if(Math.abs(v.volume-$targetVolume)>0.001||v.muted!==($targetVolume<=0)){v.volume=$targetVolume;v.muted=($targetVolume<=0)}
            if(!v.dataset.timeline){v.dataset.timeline='1';v.dataset.jumps='0';
            const syncVol=()=>{const t=+v.dataset.targetVolume;
                if(!isNaN(t)&&(Math.abs(v.volume-t)>0.001||v.muted!==(t<=0))){v.volume=t;v.muted=(t<=0)}};
            v.addEventListener('play',()=>{delete v.dataset.scriptHold;delete v.dataset.hold;delete v.dataset.playError;syncVol()});
            v.addEventListener('volumechange',syncVol);
            for(const event of ['seeking','ended'])v.addEventListener(event,()=>{delete v.dataset.scriptHold;delete v.dataset.hold});
            v.addEventListener('seeked',()=>{v.dataset.jumps=String(+v.dataset.jumps+1);syncVol()})}
            if ($resumeSeconds > 0 && !v.dataset.resumeBound) {
                v.dataset.resumeBound='1';
                const restore=()=>{
                    if(v.readyState<1)return;
                    v.removeEventListener('loadedmetadata',restore);
                    if(Number.isFinite(v.duration) && v.duration>0 && $resumeSeconds>=v.duration){
                        v.dataset.jumps=String(+v.dataset.jumps+1);
                        return;
                    }
                    if(v.currentTime<0.5)
                        v.currentTime=$resumeSeconds;
                };
                if(v.readyState>=1)restore();else v.addEventListener('loadedmetadata',restore);
            }
            $cmd;
            return JSON.stringify({dropped:v.getVideoPlaybackQuality?.().droppedVideoFrames||0,buffering:!v.paused&&!v.seeking&&v.readyState<3,t:v.currentTime,scriptHold:!!v.dataset.scriptHold&&v.paused,held:!!v.dataset.hold&&v.paused,ended:v.ended,paused:v.paused,error:v.paused?v.dataset.playError:'',p:v.paused||v.ended||v.seeking||v.readyState<3,r:v.playbackRate,n:+v.dataset.jumps,a:v.muted?0:v.volume,d:Number.isFinite(v.duration)?v.duration:0})
        })()"""){ if(id==generation && version==commandVersion && it!="null")callback?.invoke(it) }
    }
    private fun backgroundTick() {
        val audio = backgroundAudio
        voice.videoUnderLoad = false
        audio.poll()
        if (audio.failed) {
            restoreWebPlayback()
            return
        }
        if (!audio.ready || playbackState.userPaused) return
        val time = audio.position
        videoMs = time
        mediaEnded = audio.ended
        saveTime(false)
        analysisPosition = time
        analysisRate = audio.rate
        val timeline = script
        val available = timeline == null || timeline.ready(time) &&
            (!currentOptions.waitAll || timeline.complete || allowOriginal)
        if (available) timeline?.view(time)?.let { installTrack(it) }
        if (!available && enabledVoice && !allowOriginal && !audio.ended) {
            audio.play(false)
            voice.pause()
            return
        }
        if (available && enabledVoice) track?.let {
            multiSpeaker.onTick(time,audio.duration,seekCount,audio.ended,true)
            voice.sync(it,active(it.bounds,time),time,!audio.ended,seekCount,audio.rate,audio.ended)
            catchUp.update(voice.lag(),!catchUp.holding,catchUp.holding)
        } else voice.pause()
        audio.play(!catchUp.holding && !audio.ended)
        if (audio.ended && !(enabledVoice && voice.finishing(time))) {
            playbackState.abandonBackground()
            backgroundPlayback(false)
        }
    }

    private fun restoreWebPlayback() {
        val audio = backgroundAudio
        if (!audio.active) return
        val resume = !playbackState.userPaused && !audio.ended
        val seconds = audio.position / 1000.0
        if (audio.narrationOnly) {
            Toast.makeText(this,"后台原声音轨暂不可用，已继续中文配音",Toast.LENGTH_SHORT).show()
        }
        audio.close()
        cancelHold()
        scriptWaiting = false
        voice.pause()
        val action = if (resume) PLAY_VIDEO else "v.pause()"
        js("delete v.dataset.scriptHold;delete v.dataset.hold;v.currentTime=$seconds;$action")
    }

    private val tick=object:Runnable{
        override fun run(){
            if (!foreground && backgroundAudio.active) {
                if (serviceActive) backgroundTick()
            } else if (voicePicker == null && (foreground || serviceActive)) js(""){ raw ->
                val s=JSONTokener(raw).nextValue() as? String ?: return@js
                val data=JSONObject(s)
                if (data.optBoolean("missing")) {
                    missingPlayer()
                    playbackState.abandonBackground()
                    backgroundPlayback(false)
                    voice.pause()
                    return@js
                }
                loadStarted = 0L
                retried = false
                playerRetry = false
                val time=(data.getDouble("t")*1000).toLong()
                videoMs = time
                videoRate = data.getDouble("r")
                val previousSeek = seekCount
                seekCount=data.getInt("n")
                val ended = data.getBoolean("ended")
                mediaEnded = ended
                saveTime(data.getBoolean("paused"),seekCount != previousSeek)
                val shownTime = resumePoint.pending.takeIf { it > 0 } ?: time
                val held = data.getBoolean("held") && catchUp.holding
                val running = !data.getBoolean("p")
                val scriptHold = data.optBoolean("scriptHold")
                analysisRate = data.getDouble("r")
                updateScript(shownTime,running,ended,scriptHold)
                val buffering = data.optBoolean("buffering")
                val dropping = videoHealth.dropping(SystemClock.elapsedRealtime(),data.optLong("dropped"))
                voice.videoUnderLoad = buffering || dropping
                val phase = when {
                    scriptHold -> "等待配音脚本"
                    held -> "等待配音"
                    ended -> "已结束"
                    data.optString("error").isNotEmpty() -> "请点视频画面播放"
                    buffering -> "B 站缓冲"
                    data.getBoolean("p") -> "暂停"
                    dropping -> "视频掉帧"
                    else -> "播放"
                }
                pauseAction = !ended && (!data.getBoolean("paused") || scriptHold || held)
                val label = if (ended) "重播" else if (pauseAction) "暂停" else if (shownTime > 0) "继续播放" else "播放"
                findViewById<Button>(R.id.play).apply {
                    isEnabled = true
                    if (text != label) text = label
                }
                findViewById<View>(R.id.original_video).visibility =
                    if (scriptHold && !allowOriginal) View.VISIBLE else View.GONE
                val rawDuration = data.optDouble("d", 0.0)
                val durationMs = if (rawDuration.isFinite() && rawDuration > 0.0) (rawDuration * 1000).toLong() else 0L
                val clock = mediaTime(shownTime) + if (durationMs > 0) " / " + mediaTime(durationMs) else ""
                val status = if (phase == "暂停" || phase == "播放") clock else "$phase  ·  $clock"
                if (playback.text != status) playback.text = status
                if (script?.ready(time) == false || scriptHold || (script?.complete == false && currentOptions.waitAll && !allowOriginal)) voice.pause()
                else track?.let {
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
                    val mood = when (it.readings.getOrNull(i)?.tone) {
                        "question" -> " · 疑问"
                        "excited" -> " · 兴奋"
                        "serious" -> " · 严肃"
                        "gentle" -> " · 轻柔"
                        "emphasis" -> " · 强调"
                        else -> ""
                    }
                    caption.text="${it.language} · 共 ${it.bounds.size/2} 条 · $pos$mood" +
                        if (speaker >= 0) " · ${multiSpeaker.speakerLabel(speaker)}" else ""
                    updateSubtitles(it, i)
                }
                val decision = playbackState.tick(
                    paused = data.getBoolean("paused"),
                    held = held || scriptHold,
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
        restoreWebPlayback()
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
        saveTime()
        foreground=false
        playbackState.leaveForeground(SystemClock.elapsedRealtime())
        CookieManager.getInstance().flush()
        multiDialog?.onActivityPause()
        if (voicePicker != null) {
            // 试听面板打开时视频已被暂停，离开前台不应保留后台服务。
            voicePicker?.stopPreview()
            playbackState.abandonBackground()
            backgroundPlayback(false)
            voice.pause()
        } else if (playbackState.backgroundWanted && !isFinishing && clip != null) {
            backgroundPlayback(true)
        } else if (!serviceActive) voice.pause()
        super.onPause()
    }

    // A heads-up window may briefly pause a still-visible Activity. Wait until
    // the window is hidden to switch from WebView to the native audio track.
    override fun onStop() {
        val item = clip
        if (item != null && !isFinishing && !foreground && serviceActive && !backgroundAudio.active &&
            playbackState.backgroundWanted && !playbackState.userPaused) {
            cancelHold()
            val start = resumePoint.pending.takeIf { it > 0 } ?: videoMs
            val length = maxOf(item.durationMs,script?.duration ?: 0L,track?.bounds?.lastOrNull() ?: 0L)
            val narration = enabledVoice && (track != null || script != null && !allowOriginal)
            backgroundAudio.open(item.copy(durationMs=length),analysisCookie,start,videoRate,volume,narration)
            js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
            if (!backgroundAudio.ready) voice.pause()
        }
        super.onStop()
    }

    override fun onDestroy(){
        saveTime()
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
        backgroundAudio.close()
        voice.close()
        timer.removeCallbacksAndMessages(null);worker.shutdownNow();analysisWorker.shutdownNow()
        web.stopLoading();web.destroy();super.onDestroy()
    }

    private companion object {
        const val PLAY_VIDEO = "delete v.dataset.hold;v.dataset.playError='';v.play().catch(e=>v.dataset.playError=e.name)"
    }
}

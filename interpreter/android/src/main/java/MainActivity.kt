package app.interpreter.bili

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.*
import android.view.*
import android.webkit.*
import android.widget.*
import org.json.JSONTokener
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var updates: ReleaseUpdates
    private lateinit var tabs: ToolTabs
    private lateinit var web: WebView
    private lateinit var input: EditText
    private lateinit var titleView: TextView
    private lateinit var playback: TextView
    private lateinit var seekControls: SeekControls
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
    private val scriptRetry = ScriptRetry()
    private var scriptWaiting = false
    private var allowOriginal = false
    private var analysisCookie: String? = null
    private var analysisAudio: AnalysisAudio? = null
    private var speakerStarted = false
    private val analysisWorker = Executors.newSingleThreadExecutor()
    private val analysisState by lazy { findViewById<TextView>(R.id.analysis_state) }

    private var clip: Clip? = null
    private var track: Track? = null
    private var login = false
    private var opening = false
    private var openedLink = ""
    private val favorites by lazy { VideoFavorites(this) }
    private val library by lazy { VideoLibrary(this,history,favorites) }
    private var failedLink = ""
    private var reloadNeeded = false
    private var pauseAction = false

    private fun updateOpenButton() {
        val link = input.text.toString().trim()
        val state = if (scriptRetry.available(generation,link,reloadNeeded)) OpenState.RETRY_SCRIPT
            else openState(link, opening, openedLink, failedLink, reloadNeeded)
        findViewById<View>(R.id.screen).findViewById<Button>(R.id.load).apply {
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
            else -> "$recognition · $translation 翻译" + if (options.quickFor(PromptTask.TRANSLATE)) " · 快速配音" else ""
        }
        findViewById<TextView>(R.id.setup_summary).text = if (!options.analyzing) base else
            base + "\n" + listOfNotNull(
                if (options.split != AnalysisMode.OFF) "断句 · ${options.split.label}" else null,
                if (options.tone == AnalysisMode.GO) "语气 · ${options.tone.label}" else null
            ).joinToString("　")
    }

    private lateinit var listening: ListeningLayout

    private fun mediaVisible(visible: Boolean) {
        listening.media(visible,login)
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
    private val session = PlaybackSession()
    private val budget = ResourceScheduler()
    private var runMetrics = RunMetrics { SystemClock.elapsedRealtime() }
    private var runtimePage: RuntimePage? = null
    private var playerPhase = ""
    private val playbackState get() = session.state
    private val backgroundAudio by lazy { BackgroundAudio(applicationContext,worker) }
    private var videoMs = 0L
    private var videoRate = 1.0
    private val catchUp get() = session.catchUp
    private lateinit var subtitles:SubtitlePanel
    private lateinit var multiSpeaker: MultiSpeakerEngine
    private var multiDialog: MultiSpeakerDialog? = null
    private lateinit var multiButton: Button
    private lateinit var multiState: TextView
    private val multiListener: (MultiSpeakerState) -> Unit = { onMultiSpeakerState(it) }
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
                (application as InterpreterApplication).pauseBook()
                playbackState.notificationResumed()
                wakeClock()
                if (returnToVideo != null) startNext = true
                else if (!backgroundAudio.active) js(PLAY_VIDEO)
            } else {
                scriptWaiting = false
                startNext = false
                playbackState.notificationPaused()
                backgroundAudio.play(false)
                if (backgroundAudio.ready) videoMs = backgroundAudio.position
                saveTime()
                voice.pause()
                js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
            }
            playbackService.update(!playbackState.userPaused)
        }
    }

    private val playbackService by lazy {
        PlaybackServiceController(this, { volumeControl.listen(it) }) {
            if (!foreground) {
                playbackState.abandonBackground()
                voice.pause()
            }
        }
    }
    private val serviceActive get() = playbackService.active
    private fun backgroundPlayback(active: Boolean) =
        playbackService.setActive(active, !playbackState.userPaused)

    private fun cancelHold() = session.cancelHold()

    private fun seekVideo(ms: Long) {
        if (!foreground || clip == null || login || playerRetry || backgroundAudio.active || !isPlayerPage(web.url)) return
        cancelHold()
        returnToVideo = null
        scriptWaiting = false
        voice.pause()
        mediaEnded = false
        videoMs = ms
        analysisPosition = ms
        // Clear the automatic resume target before sending an explicit rewind,
        // including a seek all the way back to zero.
        saveTime(seeked=true)
        js(PlayerScript.seek(ms,!playbackState.userPaused))
        wakeClock()
    }

    private val partBar by lazy {
        PartBar(this,findViewById(R.id.player_parts),false) { item -> choosePart(item,false) }
    }
    private var returnToVideo: String? = null
    private var startNext = false
    private var autoStart = AutoStart()
    private var rewindNext = false
    private var prepared: Pair<Clip,WebView>? = null
    private var partEnd = PartEnd()

    private fun choosePart(item: Clip, automatic: Boolean) {
        input.setText(favoriteLink(item,""))
        load(known=item,automatic=automatic)
    }

    private fun advancePart(finishing: Boolean): Boolean {
        if (opening || login || clip?.let(partBar::next) == null ||
            !partEnd.consume(playbackState.userPaused,finishing,SystemClock.elapsedRealtime())) return false
        val next = clip?.let(partBar::advance) ?: return false
        choosePart(next,true)
        return true
    }

    private fun resetSession(automatic: Boolean = false) {
        returnToVideo = null
        startNext = automatic
        rewindNext = automatic
        if (!automatic) discardPrepared()
        partEnd = PartEnd()
        partBar.bind(null)
        saveTime()
        seekControls.reset()
        playerPhase = ""
        resumePoint = ResumePoint(0)
        mediaEnded = false
        backgroundAudio.close()
        videoMs = 0L
        videoRate = 1.0
        script = null
        scriptRetry.clear()
        analysisPosition = 0
        allowOriginal = false
        scriptWaiting = false
        speakerStarted = false
        analysisCookie = null
        analysisAudio = null
        analysisState.text = ""
        session.reset()
        if (::subtitles.isInitialized) subtitles.clearSubtitles()
        if (!automatic) backgroundPlayback(false)
        voice.reset()
        if (::multiSpeaker.isInitialized) multiSpeaker.reset()
    }

    private fun onMultiSpeakerState(state: MultiSpeakerState) {
        if (!state.progressOnly) {
            applySpeakerPlan()
            subtitles.refreshMarks()
        }
        if (!::multiState.isInitialized) return
        multiState.text = multiStateText(state)
        multiButton.text = if (state.speakers.isNotEmpty()) "音色与角色 · ${state.speakers.size} 位说话人" else "音色与角色"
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
        subtitles.displaySpeakers = plan.speakerIds
        voice.setSpeakerPlan(t, plan.speakerIds, plan.voices, multiSpeaker.routes())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        UiColors.install(this)
        super.onCreate(state)
        PersonalVoices.init(this)
        setContentView(R.layout.home)
        updates = ReleaseUpdates(this)
        bindAppearance { clip != null || opening || login }
        options = runCatching { settingsStore.read() }.getOrElse {
            Toast.makeText(this,"无法读取原配置，已停用云端，请重新设置",Toast.LENGTH_LONG).show()
            DubbingOptions()
        }
        val screen = findViewById<View>(R.id.home)
        screen.setOnApplyWindowInsetsListener { v,i ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(0,i.systemWindowInsetTop,0,i.systemWindowInsetBottom)
            }
            i
        }
        input = findViewById<View>(R.id.screen).findViewById(R.id.link)
        titleView = findViewById(R.id.video_title)
        playback = findViewById(R.id.playback)
        listening = ListeningLayout(this,history) { input.setText(it); load() }
        seekControls = SeekControls(this,::seekVideo)
        caption = findViewById(R.id.caption)
        multiButton = findViewById(R.id.multi_speaker)
        multiState = findViewById(R.id.multi_state)
        findViewById<View>(R.id.stage).apply {
            clipToOutline = true
            addOnLayoutChangeListener { _,l,_,r,_,oldL,_,oldR,_ ->
                if (r-l != oldR-oldL) resizeStage()
            }
        }
        updateSummary()
        val playerRoot = findViewById<View>(R.id.screen)
        bindVideoLink(input,playerRoot.findViewById(R.id.clear_link),playerRoot.findViewById(R.id.load),::updateOpenButton)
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
                tabs.refresh()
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
            listening.showPicture()
            findViewById<View>(R.id.original_video).visibility = View.GONE
            if (scriptWaiting) js("if(v.dataset.scriptHold){delete v.dataset.scriptHold;v.play().catch(e=>v.dataset.playError=e.name)}")
            scriptWaiting = false
        }
        playerRoot.findViewById<Button>(R.id.load).setOnClickListener { load() }
        action(R.id.refresh_link) {
            if (openedLink.isNotBlank()) {
                input.setText(openedLink)
                load(refresh=true)
            }
        }
        library.bind(findViewById(R.id.screen),"同声传译") { input.setText(it); load() }
        action(R.id.runtime_status) {
            runtimePage?.dismiss()
            runtimePage = RuntimePage(this,::runtimeSnapshot) { runtimePage = null }.also { it.show() }
        }
        action(R.id.packs) { showVoicePacks() }
        action(R.id.model_settings) { tabs.modelSettings() }
        action(R.id.login) {
            tabs.closeSettings()
            findViewById<RadioGroup>(R.id.workspace).check(R.id.tab_interpret)
            resetSession()
            generation++
            track = null
            clip = null
            favorites.bind(findViewById(R.id.video_star),null,"")
            showLogin(true)
            titleView.text = "请在 B 站页面登录，完成后返回播放器"
            web.loadUrl("https://passport.bilibili.com/login")
        }
        web = configurePlayer(findViewById(R.id.web))
        action(R.id.back_to_player) {
            CookieManager.getInstance().flush()
            refreshLoginState()
            if (input.text.isNotBlank()) load() else {
                showLogin(false)
                web.loadUrl("about:blank")
                titleView.text="请选择视频"
            }
        }
        findViewById<ImageButton>(R.id.play).setOnClickListener {
            if (playerRetry) {
                clip?.let { openPlayer(it,true) }
                return@setOnClickListener
            }
            cancelHold()
            if (pauseAction) {
                scriptWaiting = false
                startNext = false
                playbackState.userPausedInApp()
                saveTime()
                voice.pause()
                js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
            } else {
                (application as InterpreterApplication).pauseBook()
                playbackState.userPlayedInApp(SystemClock.elapsedRealtime())
                wakeClock()
                backgroundPlayback(true)
                if (returnToVideo != null) startNext = true else js(PLAY_VIDEO)
            }
        }
        bindOriginalVolume(playerPrefs) { value ->
            originalVolume = value
            if (backgroundAudio.active) backgroundAudio.setVolume(volume) else js("")
        }
        enabledVoice = playerPrefs.getBoolean("auto-narrate",true)
        val voiceState=findViewById<TextView>(R.id.voice_state)
        multiSpeaker = MultiSpeakerEngine(this,worker,budget) { id -> voice.retrySelection(id) }
        selectedVoice = savedVoice()
        subtitles = SubtitlePanel(this,multiSpeaker) { track }
        multiSpeaker.addListener(multiListener)
        voice = Narrator(this,budget, { choice ->
            selectedVoice = choice
            multiSpeaker.setVoice(choice)
            applySpeakerPlan()
        }) { voiceState.text = it }
        multiSpeaker.setVoice(selectedVoice)
        updateVoiceMode()
        action(R.id.personal_library) {
            personalPage(multiSpeaker,{ localPackId(selectedVoice.engine) },{ replacement,ready ->
                if (enabledVoice) voice.replaceDefault(replacement,ready)
                else {
                    selectedVoice = replacement?.let { VoiceChoice(localEngine(it.packId),it.sid.toString()) } ?: VoiceChoice()
                    saveVoice(selectedVoice)
                    multiSpeaker.setVoice(selectedVoice)
                    ready()
                }
            }) {
                promoteVoice(RoleVoice(it.id,0))
            }
        }
        action(R.id.voice_options) { voiceOrderPage(multiSpeaker) }
        action(R.id.voice_preview) { chooseVoice() }
        findViewById<Switch>(R.id.narrate_switch).setOnCheckedChangeListener { _,enabled ->
            setVoiceEnabled(enabled)
        }
        multiButton.setOnClickListener {
            if (multiDialog == null) {
                multiDialog = MultiSpeakerDialog(this, multiSpeaker,voice.output) { multiDialog = null }.also { it.show() }
            }
        }
        PlaybackBridge.toggle = onPlaybackToggle
        tabs = ToolTabs(this,{ view ->
            QuestionPage(this,view,budget,favorites,
                { clip?.let { openedLink to it } },
                { findViewById<Button>(R.id.service_settings).performClick() },
                library,{ link,answer -> tabs.book(link,answer) },::refreshLoginState)
        },{ view ->
            BookPage(this,view,budget,library,{ findViewById<Button>(R.id.service_settings).performClick() }) {
                if (clip!=null) onPlaybackToggle(false)
            }
        }) {
            if (enabledVoice) voice.start(selectedVoice,false)
        }
        if (intent.action == OPEN_BOOKS) tabs.book()
        else if (intent.action == OPEN_QUESTIONS) openQuestionResult(intent)
        else intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { openShared(it) }
        showLastExit()
    }

    private fun runtimeSnapshot(now: Long): RuntimeSnapshot {
        val timeline = script
        val voiceLoad = voice.loadSnapshot(now)
        val config = if (clip == null && !opening) options else currentOptions
        val state = when {
            opening -> "解析链接"
            clip == null && failedLink.isNotEmpty() -> "打开失败"
            clip == null -> "尚未载入视频"
            playerRetry -> "播放器未载入"
            playerPhase.isEmpty() -> "加载 B 站播放器"
            scriptWaiting -> runMetrics.waitingForScript()
            else -> playerPhase
        }
        return RuntimeSnapshot(state,clip != null,videoMs,clip?.durationMs ?: 0L,enabledVoice,voiceLoad,
            timeline?.completedSlots ?: 0,timeline?.count ?: 0,
            runMetrics,config.runtimeRoute(runMetrics.embeddedChinese),multiSpeaker.windowTiming,multiSpeaker.windowProgress,
            PersonalVoices.engineLoad(),budget.memoryLimited,budget.spare,voice.videoUnderLoad,
            analysisState.text.toString().takeIf { allowOriginal || failedLink.isNotEmpty() },videoRate)
    }

    private fun updateVoiceMode() {
        multiSpeaker.setAutoVoice(enabledVoice)
        findViewById<TextView>(R.id.voice_state).visibility = if (enabledVoice) View.VISIBLE else View.GONE
        findViewById<Switch>(R.id.narrate_switch).isChecked = enabledVoice
    }

    private fun setVoiceEnabled(enabled: Boolean) {
        if (enabled == enabledVoice) return
        enabledVoice = enabled
        playerPrefs.edit().putBoolean("auto-narrate",enabled).apply()
        updateVoiceMode()
        if (enabled) {
            voice.start(selectedVoice,clip!=null)
            applySpeakerPlan()
        } else {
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

    private fun promoteVoice(v: RoleVoice) {
        if (multiSpeaker.prefer(v)) {
            setVoiceEnabled(true)
            Toast.makeText(this,"已移到对应音色列表首位",Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this,"此音色没有可用的性别标记，可在角色列表中单独指定",Toast.LENGTH_LONG).show()
        }
    }

    private fun showVoicePacks() {
        VoicePackDialog(this) { pack, sid ->
            promoteVoice(RoleVoice(pack.id,sid))
        }.show()
    }

    private fun chooseVoice() {
        val pickerSession = generation
        session.invalidate()
        voice.pause()
        js("if (!v.paused) { v.dataset.preview='1'; v.pause() }")
        val picker = VoicePicker(this, selectedVoice, enabledVoice, { setVoiceEnabled(false) }, { choice, speech ->
            setVoiceEnabled(true)
            voice.use(choice, speech)
        }, { pack, sid ->
            promoteVoice(RoleVoice(pack.id,sid))
        }, { choice ->
            promoteVoice(RoleVoice(requireNotNull(choice.engine),requireNotNull(choice.name).toInt()))
        }) {
            voicePicker = null
            if (pickerSession == generation && !isFinishing && !isDestroyed) {
                js("""if (v.dataset.preview) {
                    delete v.dataset.preview;
                    if (v.paused && !v.ended) v.play().catch(e=>v.dataset.playError=e.name)
                }""")
            }
        }
        voicePicker = picker
        picker.show()
    }

    private fun playControl(label: String, enabled: Boolean) {
        val control = findViewById<ImageButton>(R.id.play)
        control.isEnabled = enabled
        if (control.contentDescription == label) return
        control.contentDescription = label
        control.tooltipText = label
        control.setImageResource(when (label) {
            "暂停" -> R.drawable.listen_pause
            "重播", "重载视频" -> R.drawable.listen_replay
            "加载中" -> R.drawable.listen_wait
            else -> R.drawable.listen_play
        })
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

        opening = false
        openedLink = ""
        failedLink = ""
        mediaVisible(false)
        updateOpenButton()
        resizeStage()
    }

    private fun load(refresh: Boolean = false, known: Clip? = null, automatic: Boolean = false){
        val text=input.text.toString().trim()
        if (text.isEmpty()) return
        if (!refresh && known == null) scriptRetry.take(generation,text,reloadNeeded)?.let { retry ->
            updateOpenButton()
            analysisState.text = "保留播放进度，正在重试配音分析…"
            retry()
            return
        }
        val id=++generation
        val metrics = RunMetrics { SystemClock.elapsedRealtime() }
        runMetrics = metrics
        val resolving = metrics.link.start()
        val config = options
        currentOptions = config
        voicePicker?.dismiss()
        resetSession(automatic)
        if (enabledVoice) voice.videoRequested()
        showLogin(false)
        clip=null;track=null;seekCount=0
        favorites.bind(findViewById(R.id.video_star),null,"")
        opening = true
        reloadNeeded = false
        updateOpenButton()
        titleView.visibility = View.VISIBLE
        pauseAction = false
        playControl("播放",false)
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
                metrics.link.finish(resolving,failed=true)
                generation++
                opening = false
                if (automatic) backgroundPlayback(false)
                failedLink = text
                titleView.text = "链接解析超时，请重试"
                updateOpenButton()
            }
        },25000)
        worker.execute resolve@{
            if (id != generation) return@resolve
            val result=runCatching { known ?: store.resolve(text,refresh) { id == generation } }
            metrics.link.finish(resolving,failed=result.isFailure)
            runOnUiThread {
                if(id!=generation)return@runOnUiThread
                opening = false
                result.onFailure {
                    if (automatic) backgroundPlayback(false)
                    failedLink = text
                    titleView.text = if (it is java.io.IOException) "无法连接 B 站，请检查网络后重试" else it.message ?: "无法打开，请检查视频链接"
                    updateOpenButton()
                }.onSuccess {
                    openedLink = text
                    reloadNeeded = options != config
                    updateOpenButton()
                    history.record(text, it)
                    resumePoint = ResumePoint(if (automatic) 0L else history.position(it.id,it.cid))
                    analysisPosition = resumePoint.pending
                    mediaVisible(true)
                    favorites.bind(findViewById(R.id.video_star),it,text)
                    clip=it;titleView.text=it.title;caption.text="正在读取字幕…"
                    tabs.refresh()
                    partBar.bind(it)
                    openPlayer(it,true)
                    if (startNext && !foreground && !playbackState.userPaused && serviceActive) {
                        rewindNext = false
                        startNext = false
                        val now = SystemClock.elapsedRealtime()
                        playbackState.userPlayedInApp(now)
                        playbackState.leaveForeground(now)
                        session.useNativeClock(true)
                        backgroundAudio.open(it,analysisCookie,0L,1.0,volume,enabledVoice)
                    }
                }
            }
            val item=result.getOrNull() ?: return@resolve
            if (id != generation) return@resolve
            fun post(block: () -> Unit) = runOnUiThread { if (id == generation) block() }
            fun originals(cues: List<Cue>) = post {
                if (!speakerStarted) {
                    speakerStarted = true
                    multiSpeaker.setTrack(item,checkNotNull(analysisAudio),Track("",longArrayOf(),emptyList()),config)
                }
                multiSpeaker.offerOriginal(cues)
            }
            fun report(e: Exception, retry: (() -> Unit)? = null) {
                post {
                    val reason = analysisFailure(e)
                    if (retry == null) failedLink = text
                    else {
                        val original = allowOriginal
                        scriptRetry.failed(id,text) {
                            allowOriginal = original
                            retry()
                        }
                    }
                    updateOpenButton()
                    val label = if (retry == null) "重试" else "重试分析"
                    val fallback = if (script?.chinese != null) " · 继续使用本地中文字幕" else ""
                    analysisState.text = "$reason$fallback · 可点「$label」"
                    listening.offerRetry()
                    if (script?.chinese == null) caption.text = "配音未完成，可继续原视频"
                    allowOriginal = true
                }
            }
            try {
                val source = metrics.subtitles.measure { store.subtitles(item,cookie,refresh) { id == generation } }
                metrics.embeddedChinese = source?.chinese == true
                if (id != generation) return@resolve
                check(source != null || config.recognition != Recognition.OFF) { "无字幕，请在「字幕与翻译选项」中开启语音识别" }
                val shared = AnalysisAudio(applicationContext,item,cookie,source == null) { id != generation }
                post { analysisAudio = shared }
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
                fun analyze(retry: Boolean) {
                    val timeline = ScriptTimeline(duration,prepared?.first,config.slotMs(prepared != null))
                    post {
                        if (!retry) {
                            script = timeline
                            if (prepared == null) {
                                caption.text = "正在准备配音"
                                analysisState.text = "正在准备字幕与配音…"
                            }
                        }
                    }
                    // Keep the currently usable timeline until its replacement covers the
                    // playhead. The new attempt can replay cached minutes without duplicates.
                    fun deliver(minute: Int, lines: List<Cue>, preview: Boolean) = post {
                        if (preview) timeline.preview(minute,lines) else timeline.publish(minute,lines)
                        if (retry && script !== timeline && timeline.ready(analysisPosition)) {
                            script = timeline
                        }
                    }
                    analysisWorker.execute {
                        if (id != generation) return@execute
                        try {
                            DubbingPipeline(applicationContext,item,shared,config,{ id != generation },
                                { analysisPosition }, { message -> post { analysisState.text = message } },
                                { lines -> if (prepared == null) originals(lines) },
                                { minute, lines -> deliver(minute,lines,false) },
                                { minute, lines -> deliver(minute,lines,true) },
                                paused = { playbackState.userPaused || config.waitAll },
                                speed = { analysisRate }, seek = { seekCount },
                                resources = budget, voiceEnabled = { enabledVoice },metrics = metrics,
                                defer = { minute, from -> post { timeline.defer(minute,from) } })
                                .run(prepared?.second ?: source,duration)
                        } catch (e: Exception) { report(e) { analyze(true) } }
                    }
                }
                analyze(false)
            } catch (e: Exception) { report(e) }
        }
    }

    private fun installTrack(updated: Track) {
        val item = clip ?: return
        val old = track
        if (old === updated) return
        if (old?.acceptsExtension(updated) == true) voice.extend(old,updated)
        track = updated
        if (!speakerStarted) {
            speakerStarted = true
            multiSpeaker.setTrack(item,checkNotNull(analysisAudio),updated,currentOptions)
        } else multiSpeaker.updateScript(updated)
        caption.text = "${updated.language} · ${updated.lines.size} 条"
    }

    private fun updateScript(time: Long, running: Boolean, ended: Boolean, pausedForScript: Boolean) {
        analysisPosition = time
        val timeline = script
        val ready = session.scriptReady(timeline,time,currentOptions.waitAll,allowOriginal,track != null)
        if (ready) timeline?.view(time)?.let { installTrack(it) }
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
        if (!ready && timeline != null) caption.text = if (allowOriginal) "此段配音准备中 · 播放原视频" else "等待配音脚本"
    }

    private fun resumeHeldVideo() {
        js("""if(v.dataset.hold && v.paused && !v.seeking && !v.ended){
            delete v.dataset.hold;v.play().catch(e=>v.dataset.playError=e.name)
        }""")
    }

    private var playerRetry = false
    private var loadStarted = 0L
    private var retried = false
    private fun discardPrepared() {
        val view = prepared?.second ?: return
        prepared = null
        view.stopLoading()
        view.destroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configurePlayer(player: WebView) = player.apply {
        settings.javaScriptEnabled=true
        settings.domStorageEnabled=true
        // WebView latches the gesture policy on navigation. The URL disables autoplay.
        settings.mediaPlaybackRequiresUserGesture=false
        settings.allowFileAccess=false
        settings.allowContentAccess=false
        CookieManager.getInstance().setAcceptCookie(true)
        webViewClient=object: WebViewClient(){
            override fun onPageFinished(view: WebView, url: String) {
                if (view === web && login) {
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

    private fun prepareNext(time: Long, duration: Long, stable: Boolean) {
        if (prepared == null && !shouldPrepareNext(time,duration)) return
        val next = clip?.let(partBar::next)
        if (prepared?.first != next) discardPrepared()
        if (next == null || prepared != null || !foreground || !stable ||
            !shouldPrepareNext(time,duration)) return
        val view = configurePlayer(WebView(this))
        prepared = next to view
        view.loadUrl(next.playerUrl)
    }

    private fun promotePrepared(item: Clip): Boolean {
        val (expected, view) = prepared ?: return false
        if (expected != item || !isPlayerPage(view.url)) return false
        prepared = null
        val stage = findViewById<FrameLayout>(R.id.stage)
        val old = web
        stage.removeView(old)
        web = view
        view.id = R.id.web
        stage.addView(view,old.layoutParams)
        old.destroy()
        return true
    }

    private fun openPlayer(item:Clip, fresh:Boolean, byPage:Boolean = false) {
        autoStart = AutoStart()
        session.invalidate()
        seekControls.reset()
        playerRetry = false
        retried = !fresh
        loadStarted = SystemClock.elapsedRealtime()
        if (returnToVideo == null && videoMs > 0 && resumePoint.pending == 0L && !mediaEnded) resumePoint = ResumePoint(videoMs)
        if (!fresh || !startNext || !promotePrepared(item)) {
            discardPrepared()
            web.stopLoading()
            web.loadUrl(if (byPage) item.pageUrl else item.playerUrl)
        }
        wakeClock()
        playControl("加载中",false)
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
            startNext = false
            playControl("重载视频",true)
            playback.text = "播放器未载入，点中间按钮重试"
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
        val poll = if (callback != null) session.beginPoll(SystemClock.elapsedRealtime()) ?: return else null
        val resumeSeconds = resumePoint.pending / 1000.0
        val targetVolume = if (backgroundAudio.active) 0.0 else volume
        web.evaluateJavascript(session.playerScript(cmd,targetVolume,resumeSeconds)) { raw ->
            if (poll != null && session.accept(poll) && id == generation && raw != "null") callback?.invoke(raw)
        }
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
        if (!audio.ended && time > 0L) partEnd.playing()
        mediaEnded = audio.ended
        saveTime(false)
        analysisPosition = time
        analysisRate = audio.rate
        val timeline = script
        val available = session.scriptReady(timeline,time,currentOptions.waitAll,allowOriginal,track != null)
        if (available) timeline?.view(time)?.let { installTrack(it) }
        if (!available && enabledVoice && !allowOriginal && !audio.ended) {
            audio.play(false)
            voice.pause()
            return
        }
        if (available && enabledVoice) track?.let {
            session.synchronize(it,time,audio.duration,audio.rate,seekCount,audio.ended,true,
                !audio.ended && !catchUp.holding,catchUp.holding,voice,multiSpeaker)
        } else voice.pause()
        audio.play(!catchUp.holding && !audio.ended)
        if (audio.ended) {
            val finishing = enabledVoice && voice.finishing(time)
            if (advancePart(finishing) || finishing) return
            playbackState.abandonBackground()
            backgroundPlayback(false)
        }
    }

    private fun restoreWebPlayback() {
        val audio = backgroundAudio
        if (!audio.active) return
        audio.poll()
        videoMs = audio.position
        videoRate = audio.rate
        mediaEnded = audio.ended
        startNext = !playbackState.userPaused && !audio.ended
        rewindNext = false
        autoStart = AutoStart()
        resumePoint = ResumePoint(0)
        returnToVideo = PlayerScript.returnFromAudio(videoMs,seekCount,videoRate)
        loadStarted = SystemClock.elapsedRealtime()
        playback.text = "同步播放进度…"
        if (audio.narrationOnly) {
            Toast.makeText(this,"后台原声音轨暂不可用，已继续中文配音",Toast.LENGTH_SHORT).show()
        }
        audio.close()
        session.useNativeClock(false)
        scriptWaiting = false
        voice.pause()
        // The next poll also retries if the WebView was suspended or still loading.
        wakeClock()
    }

    private val tick=object:Runnable{
        override fun run(){
            if (!foreground && backgroundAudio.active) {
                if (serviceActive) backgroundTick()
            } else if (!playerRetry && voicePicker == null && (foreground || serviceActive)) js(returnToVideo ?: if (rewindNext && startNext) PlayerScript.rewind else ""){ raw ->
                val s=JSONTokener(raw).nextValue() as? String ?: return@js
                val data=JSONObject(s)
                if (data.optBoolean("missing")) {
                    missingPlayer()
                    playbackState.abandonBackground()
                    backgroundPlayback(false)
                    voice.pause()
                    return@js
                }
                if (data.optBoolean("rewinding") || data.optBoolean("returning")) {
                    missingPlayer()
                    return@js
                }
                val mediaCid = data.optLong("mediaCid")
                val expected = clip ?: return@js
                val rawDuration = data.optDouble("d", 0.0)
                val durationMs = if (rawDuration.isFinite() && rawDuration > 0.0) (rawDuration * 1000).toLong() else 0L
                if (!data.optBoolean("seekBusy") && expected.wrongPart(mediaCid,durationMs,partBar.siblings())) {
                    // Never save the other episode's time or feed it to the narrator.
                    voice.pause()
                    js("v.pause()")
                    discardPrepared()
                    if (!retried) openPlayer(expected,false,byPage=true)
                    else {
                        playerRetry = true
                        startNext = false
                        backgroundPlayback(false)
                        playback.text = "视频与字幕分集不一致，已暂停朗读"
                        playControl("重载视频",true)
                    }
                    return@js
                }
                returnToVideo = null
                rewindNext = false
                loadStarted = 0L
                if (!data.optBoolean("seekBusy")) retried = false
                playerRetry = false
                val actual = (data.getDouble("t")*1000).toLong()
                val ended = data.getBoolean("ended")
                val paused = data.getBoolean("paused")
                val invalid = data.optBoolean("invalidResume")
                val manual = data.optBoolean("manualSeek") && resumePoint.pending > 0
                val restoring = resumePoint.awaitingPlayer(actual,paused,data.optBoolean("seekBusy"),
                    ended,manual,invalid,data.optBoolean("restoreFailed"))
                val time = if (restoring) resumePoint.pending else actual
                videoMs = if (restoring) 0L else time
                videoRate = data.getDouble("r")
                val previousSeek = seekCount
                seekCount = data.getInt("n")
                if (seekCount != previousSeek) script?.discardPreview()
                mediaEnded = ended
                if (!restoring) saveTime(paused,seekCount != previousSeek || invalid || manual)
                val shownTime = resumePoint.pending.takeIf { it > 0 } ?: time
                val held = data.getBoolean("held") && catchUp.holding
                val running = !restoring && !data.getBoolean("p")
                val scriptHold = data.optBoolean("scriptHold")
                analysisRate = data.getDouble("r")
                updateScript(shownTime,running,ended,scriptHold)
                val buffering = data.optBoolean("buffering")
                val dropping = videoHealth.dropping(SystemClock.elapsedRealtime(),data.optLong("dropped"))
                voice.videoUnderLoad = buffering || dropping
                if (data.optString("error").isNotEmpty() && paused) listening.showPicture()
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
                playerPhase = phase
                pauseAction = !ended && (!data.getBoolean("paused") || scriptHold || held)
                val label = if (ended) "重播" else if (pauseAction) "暂停" else if (shownTime > 0) "继续播放" else "播放"
                playControl(label,true)
                findViewById<View>(R.id.original_video).visibility =
                    if (scriptHold && !allowOriginal) View.VISIBLE else View.GONE
                prepareNext(shownTime,durationMs,running && !dropping && !ended)
                val clock = mediaTime(shownTime) + if (durationMs > 0) " / " + mediaTime(durationMs) else ""
                val status = if (phase == "暂停" || phase == "播放") clock else "$phase  ·  $clock"
                seekControls.update(shownTime,durationMs,status)
                if (restoring || scriptHold || data.optBoolean("seekBusy") || !session.scriptReady(script,time,currentOptions.waitAll,allowOriginal,track != null)) voice.pause()
                else track?.let {
                    val sync = session.synchronize(it,time,durationMs,videoRate,seekCount,ended,
                        enabledVoice,running,held,voice,multiSpeaker)
                    val i = sync.line
                    when (sync.action) {
                        VideoAction.HOLD -> js("if(!v.paused && !v.seeking && !v.ended){v.dataset.hold='1';v.pause()}")
                        VideoAction.RESUME -> resumeHeldVideo()
                        VideoAction.NONE -> Unit
                    }
                    val pos=if(i<0)"间隔" else "第 ${i+1} 条"
                    val mood = when (it.readings.getOrNull(i)?.tone) {
                        "question" -> " · 疑问"
                        "excited" -> " · 兴奋"
                        "serious" -> " · 严肃"
                        "gentle" -> " · 轻柔"
                        "emphasis" -> " · 强调"
                        else -> ""
                    }
                    val description="${it.language} · 共 ${it.bounds.size/2} 条 · $pos$mood"
                    if (caption.text != description) caption.text = description
                    subtitles.updateSubtitles(it, i)
                }
                if (running && !ended) partEnd.playing()
                if (startNext && !data.optBoolean("seekBusy") && !ended && !playbackState.userPaused) {
                    val now = SystemClock.elapsedRealtime()
                    if (running || scriptHold || held) startNext = false
                    else if (paused && autoStart.request(now)) {
                        playbackState.userPlayedInApp(now)
                        backgroundPlayback(true)
                        js(PLAY_VIDEO)
                        return@js
                    } else if (paused && autoStart.exhausted(now)) {
                        startNext = false
                        playback.text = "自动播放未启动，请点播放"
                    }
                }
                val finishing = ended && enabledVoice && voice.finishing(time)
                if (ended && !restoring && advancePart(finishing)) return@js
                val decision = playbackState.tick(
                    paused = data.getBoolean("paused"),
                    held = held || scriptHold,
                    ended = ended,
                    voiceFinishing = finishing,
                    playError = data.optString("error"),
                    now = SystemClock.elapsedRealtime()
                )
                if (decision.pauseVoice) voice.pause()
                backgroundPlayback(decision.serviceWanted)
                playbackService.update(!playbackState.userPaused)
                if (decision.playVideo) js(PLAY_VIDEO)
            }
            if (clip != null && (foreground || serviceActive) && !timer.hasCallbacks(this))
                timer.postDelayed(this,if (playbackState.userPaused) 350L else 100L)
        }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == OPEN_BOOKS) tabs.book()
        else if (intent.action == OPEN_QUESTIONS) openQuestionResult(intent)
        if (intent.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { openShared(it) }
        }
    }

    private fun openQuestionResult(request: Intent) {
        tabs.destination(request.getStringExtra(OPEN_SESSION).orEmpty(),request.getIntExtra(OPEN_TURN,0))
        setIntent(Intent(this,MainActivity::class.java))
    }

    private fun openShared(text: String) {
        if (tabs.receive(text)) return
        input.setText(text)
        load()
    }

    @Suppress("DEPRECATION")
    @Deprecated("Legacy back dispatch")
    override fun onBackPressed() {
        if (tabs.closeSettings()) return
        if (findViewById<View>(R.id.screen).visibility == View.VISIBLE && listening.back()) return
        if (!tabs.back()) super.onBackPressed()
    }

    private fun wakeClock() {
        timer.removeCallbacks(tick)
        timer.post(tick)
    }

    override fun onResume() {
        super.onResume()
        foreground=true
        updates.resume()
        tabs.resume()
        runtimePage?.resume()
        playbackState.enterForeground()
        if (backgroundAudio.active) restoreWebPlayback() else wakeClock()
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
        updates.pause()
        tabs.pause()
        runtimePage?.pause()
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
            session.useNativeClock(true)
            val start = resumePoint.pending.takeIf { it > 0 } ?: videoMs
            val length = maxOf(item.durationMs,script?.duration ?: 0L,track?.bounds?.lastOrNull() ?: 0L)
            val narration = enabledVoice && (track != null || script != null && !allowOriginal)
            backgroundAudio.open(item.copy(durationMs=length),analysisCookie,start,videoRate,volume,narration)
            js("delete v.dataset.scriptHold;delete v.dataset.hold;v.pause()")
            if (!backgroundAudio.ready) voice.pause()
        }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            budget.memoryPressure(SystemClock.elapsedRealtime())
            if (::voice.isInitialized) voice.trimModels()
            analysisAudio?.trim()
            tabs.trim()
        }
    }

    override fun onDestroy(){
        seekControls.reset()
        listening.close()
        tabs.close()
        runtimePage?.dismiss()
        saveTime()
        if (PlaybackBridge.toggle === onPlaybackToggle) PlaybackBridge.toggle = null
        subtitles.close()
        backgroundPlayback(false)
        session.reset()
        scriptRetry.clear()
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
        discardPrepared()
        web.stopLoading();web.destroy();super.onDestroy()
    }

    private companion object {
        const val PLAY_VIDEO = "delete v.dataset.hold;v.dataset.playError='';v.play().catch(e=>v.dataset.playError=e.name)"
    }
}

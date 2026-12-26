package app.interpreter.bili

import android.app.Activity
import android.app.Dialog
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class VoicePicker(
    private val activity: Activity,
    selection: VoiceChoice,
    enabled: Boolean,
    originalOnly: () -> Unit,
    private val apply: (VoiceChoice, ChineseSpeech) -> Unit,
    private val applyLocal: (VoicePack, Int) -> Unit,
    private val applyCloud: (VoiceChoice) -> Unit,
    private val book: Boolean = false,
    private val onClose: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val app = activity.applicationContext
    private val store = VoicePackStore(app)
    private val engines = activity.speechEngines()
    private val services = app.servicesOrEmpty()
    private var previewCall: CloudSpeech? = null
    private val previewText = "你好，这是中文配音试听。今天的故事，从这里开始。"
    private val content = activity.layoutInflater.inflate(R.layout.voices, null)
    private val engineButton = content.findViewById<Button>(R.id.choose_engine)
    private val voiceButton = content.findViewById<Button>(R.id.choose_voice)
    private val hint = content.findViewById<TextView>(R.id.voice_hint)
    private val preview = content.findViewById<Button>(R.id.preview_voice)
    private val page = PlayerPage(activity,if (book) "听书音色" else "音色试听")
    private val dialog = page.dialog
    private var submenu: Dialog? = null
    private val save = page.end.apply {
        text = if (book) "保存" else if (enabled) "应用" else "启用"
        visibility = android.view.View.VISIBLE
    }
    init {
        content.setBackgroundResource(R.drawable.panel)
        content.setPadding(page.dp(16),page.dp(16),page.dp(16),page.dp(16))
        page.content.addView(content)
        if (!book) page.content.addView(page.text("应用后，已标注性别的音色会移到对应优先级首位。系统语音只在没有匹配音色时使用。",14f))
        if (enabled) page.content.addView(page.action("只听视频原声").apply {
            setOnClickListener { originalOnly(); dialog.dismiss() }
        })
    }
    private var candidate: ChineseSpeech? = null
    private var choice = selection
    @Volatile private var previewId = 0
    private var closed = false
    private var localPack: VoicePack? = null
    private var localTts: SherpaTts? = null
    private var localSid = 0
    private var localToken = 0
    private var player: MediaPlayer? = null
    private var previewFile: File? = null
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "voice-preview").apply { isDaemon = true }
    }


    fun show() {
        dialog.setOnDismissListener {
            closed = true
            submenu?.dismiss()
            stopPreview()
            localToken++
            candidate?.close()
            candidate = null
            localTts?.let { old ->
                localTts = null
                worker.execute { old.close() }
            }
            worker.shutdown()
            onClose()
        }
        page.show()
        engineButton.setOnClickListener {
            val localPacks = PersonalVoices.favorites + VoicePackCatalog.packs.filter { store.installedDir(it) != null }
            val ids: List<String?> = services.voices.map { it.engine } + listOf(null) + engines.keys.sortedBy { engines[it] } + localPacks.map { localEngine(it.id) }
            val labels = ids.map { id ->
                when {
                    id == null -> "跟随系统"
                    services.cloud(id) != null -> "云端 · " + services.cloud(id)!!.name
                    localPackId(id) != null -> {
                        val pack = VoicePackCatalog.byId(localPackId(id)!!)
                        "本地音色包 · " + (pack?.displayTitle ?: id)
                    }
                    else -> engines[id] ?: id
                }
            }
            val current = ids.indexOf(choice.engine).let { if (it >= 0) it else 0 }
            val hint = if (PersonalVoices.available && PersonalVoices.records.any { !it.favorite })
                "要在这里选择个人音色，请先到「个人音色库」收藏。" else null
            choose("语音引擎", labels, current, hint) { i ->
                if (ids[i] != choice.engine) connect(choice.inEngine(ids[i]))
            }
        }
        voiceButton.setOnClickListener {
            val config = services.cloud(choice.engine)
            val provider = config?.kind?.tts
            if (provider != null) {
                val voices = provider.voices
                choose(config.name,voices.map { it.label },voices.indexOfFirst { it.sid.toString() == choice.name }) { i ->
                    stopPreview()
                    choice = config.choice(voices[i].sid)
                    showSelection()
                }
                return@setOnClickListener
            }
            val pack = localPack
            if (pack != null) {
                if (localTts == null) return@setOnClickListener
                if (pack.voices.isNotEmpty()) {
                    chooseCatalogVoice(pack)
                    return@setOnClickListener
                }
                if (pack.speakers <= 1) return@setOnClickListener
                val labels = List(pack.speakers) { "说话人 ${it + 1}" }
                choose("选择说话人", labels, localSid) { i ->
                    stopPreview()
                    localSid = i
                    choice = VoiceChoice(localEngine(pack.id), i.toString())
                    showSelection()
                }
                return@setOnClickListener
            }
            val options = candidate?.options ?: return@setOnClickListener
            val labels = listOf("默认中文") + options.map {
                val kind = if (it.isNetworkConnectionRequired) "联网" else "本地"
                "${it.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)} · $kind\n${it.name}"
            }
            choose("中文音色", labels, options.indexOfFirst { it.name == choice.name } + 1) { i ->
                stopPreview()
                choice = choice.copy(name = options.getOrNull(i - 1)?.name)
                showSelection()
            }
        }
        preview.setOnClickListener {
            if (localPack != null || services.cloud(choice.engine) != null) auditionFile() else audition()
        }
        save.setOnClickListener {
            stopPreview()
            if (services.cloud(choice.engine) != null) {
                applyCloud(choice)
                dialog.dismiss()
                return@setOnClickListener
            }
            val pack = localPack
            if (pack != null) {
                if (localTts == null) return@setOnClickListener
                applyLocal(pack, localSid)
                dialog.dismiss()
                return@setOnClickListener
            }
            val speech = candidate ?: return@setOnClickListener
            if (speech.select(choice.name)) {
                candidate = null
                apply(choice, speech)
                dialog.dismiss()
            } else hint.text = "无法使用该音色，请更换后再保存"
        }
        connect(choice)
    }

    private fun choose(title: String, labels: List<String>, index: Int, hint: String? = null, select: (Int) -> Unit) {
        val picker = ChoicePage(activity,title,labels,index,hint)
        submenu = picker.dialog
        picker.show(choose=select)
    }

    private fun connect(newChoice: VoiceChoice) {
        stopPreview()
        preview.text = "试听中文"
        val packId = localPackId(newChoice.engine)
        if (packId != null) {
            val pack = VoicePackCatalog.byId(packId)
            if (pack != null && store.installedDir(pack) != null) {
                connectLocal(newChoice, pack)
                return
            }
            connect(VoiceChoice())
            hint.text = "音色包文件缺失，请先在「音色包」里重新下载"
            return
        }
        localToken++
        localPack = null
        localTts?.let { old ->
            localTts = null
            worker.execute { old.close() }
        }
        candidate?.close()
        candidate = null
        val cloud = services.cloud(newChoice.engine)
        if (cloud != null) {
            choice = cloud.choice(newChoice.name?.toIntOrNull())
            engineButton.text = "云端 · " + cloud.name
            voiceButton.isEnabled = true
            save.isEnabled = true
            preview.isEnabled = true
            preview.text = "试听 · 调用 1 次"
            showSelection()
            return
        }
        choice = newChoice
        engineButton.text = engines[choice.engine] ?: "跟随系统"
        voiceButton.text = "正在读取音色…"
        hint.text = ""
        voiceButton.isEnabled = false
        save.isEnabled = false
        preview.isEnabled = false
        candidate = ChineseSpeech(activity, choice.engine) { speech, ok ->
            if (speech !== candidate) return@ChineseSpeech
            if (!ok) {
                speech.close()
                candidate = null
                voiceButton.text = "没有可用的中文音色"
                hint.text = "请选择其他引擎，或在手机系统设置中安装中文语音包"
                return@ChineseSpeech
            }
            choice = choice.availableIn(speech.options.map { it.name })
            voiceButton.isEnabled = speech.options.isNotEmpty()
            save.isEnabled = true
            preview.isEnabled = true
            showSelection()
        }
    }

    private fun connectLocal(newChoice: VoiceChoice, pack: VoicePack) {
        localToken++
        candidate?.close()
        candidate = null
        localTts?.let { old ->
            localTts = null
            worker.execute { old.close() }
        }
        localPack = pack
        val sid = if (pack.voices.isNotEmpty()) {
            val requested = newChoice.name?.toIntOrNull()
            pack.voices.find { it.sid == requested }?.sid ?: pack.defaultSid()
        } else {
            (newChoice.name?.toIntOrNull() ?: 0).coerceIn(0, maxOf(0, pack.speakers - 1))
        }
        localSid = sid
        choice = VoiceChoice(localEngine(pack.id), sid.toString())
        engineButton.text = pack.displayTitle
        voiceButton.text = "正在加载音色…"
        voiceButton.isEnabled = false
        save.isEnabled = false
        preview.isEnabled = false
        hint.text = pack.summary
        val token = ++localToken
        worker.execute {
            val loaded = store.installedDir(pack)?.let { dir -> runCatching { SherpaTts(pack, dir) } }
            main.post {
                if (closed || token != localToken || pack !== localPack) {
                    loaded?.getOrNull()?.close()
                    return@post
                }
                val tts = loaded?.getOrNull()
                if (tts == null) {
                    voiceButton.text = "没有可用的本地音色"
                    hint.text = "音色包加载失败：${loaded?.exceptionOrNull()?.message ?: "文件缺失，请重新下载"}"
                    return@post
                }
                if (pack.voices.isNotEmpty() && tts.speakers != pack.speakers) {
                    tts.close()
                    voiceButton.text = "音色包版本不匹配"
                    hint.text = "期望 ${pack.speakers} 个音色，实际 ${tts.speakers} 个；请重新下载该音色包"
                    return@post
                }
                localTts = tts
                voiceButton.isEnabled = pack.voices.isNotEmpty() || pack.speakers > 1
                save.isEnabled = true
                preview.isEnabled = true
                showSelection()
            }
        }
    }

    private fun chooseCatalogVoice(pack: VoicePack) {
        val groups = pack.voiceGroups()
        if (groups.isEmpty()) return
        val currentGroup = groups.indexOfFirst { group -> group.second.any { it.sid == localSid } }
            .coerceAtLeast(0)
        choose("选择音色分组", groups.map { "${it.first}（${it.second.size}）" }, currentGroup) { gi ->
            val voices = groups[gi].second
            val labels = voices.map { it.label }
            val current = voices.indexOfFirst { it.sid == localSid }
                .let { if (it >= 0) it else voices.indexOfFirst { it.sid == pack.defaultSid() } }
                .coerceAtLeast(0)
            choose(groups[gi].first, labels, current) { vi ->
                stopPreview()
                localSid = voices[vi].sid
                choice = VoiceChoice(localEngine(pack.id), localSid.toString())
                showSelection()
            }
        }
    }

    private fun showSelection() {
        val cloud = services.cloud(choice.engine)
        if (cloud != null) {
            val provider = requireNotNull(cloud.kind.tts)
            voiceButton.text = provider.voice(choice.name?.toIntOrNull())?.label
            hint.text = provider.model + "\n试听和配音会把朗读文字发送至" + provider.title + "，可能产生费用。"
            return
        }
        val pack = localPack
        if (pack != null) {
            if (localTts == null) return
            voiceButton.text = pack.voiceLabel(localSid)
                ?: if (pack.speakers > 1) "说话人 ${localSid + 1}（共 ${pack.speakers} 人）" else "单人音色"
            hint.text = "${pack.summary}\n${pack.license}"
            return
        }
        val options = candidate?.options ?: return
        val selected = options.find { it.name == choice.name }
        voiceButton.text = selected?.name ?: "默认中文"
        hint.text = when {
            options.isEmpty() -> "引擎仅提供默认中文语音"
            selected?.isNetworkConnectionRequired == true -> "联网音色，试听和配音时文字可能发送给该语音服务"
            selected == null -> "共 ${options.size} 种中文音色，点击上方选择"
            else -> selected.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE) + " · 本地音色"
        }
    }

    private fun audition() {
        val speech = candidate ?: return
        stopPreview()
        if (!speech.select(choice.name)) {
            hint.text = "无法使用该音色，请更换音色"
            return
        }
        val id = "preview-$previewId"
        speech.engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) {}
            override fun onError(utteranceId: String) {
                main.post {
                    if (speech === candidate && utteranceId == "preview-$previewId")
                        hint.text = "试听失败，请检查语音包或网络"
                }
            }
        })
        showSelection()
        if (speech.engine.speak(previewText, TextToSpeech.QUEUE_FLUSH, Bundle(), id) != TextToSpeech.SUCCESS)
            hint.text = "试听失败，请检查语音包或网络"
    }

    private fun auditionFile() {
        val pack = localPack
        val tts = localTts
        val cloud = services.cloud(choice.engine)
        if (cloud == null && tts == null) return
        val sid = choice.name?.toIntOrNull() ?: localSid
        stopPreview()
        val call = if (cloud != null) CloudSpeech() else null
        previewCall = call
        val id = previewId
        hint.text = "正在合成试听…"
        worker.execute {
            val file = runCatching { File.createTempFile("preview-", ".wav", app.cacheDir) }.getOrNull()
            val result = runCatching {
                val out = file ?: error("无法写入试听缓存")
                if (call != null && cloud != null) {
                    call.render(cloud,sid,"你还读书吗？我用 ChatGPT 整理了这份报告，效率提高了百分之十。",out)
                } else {
                    val selected = requireNotNull(pack)
                    val raw = "我用 Python 和 ChatGPT 分析了今年的 GDP 数据。"
                    val helper = EnglishAssist.select(selected,raw) { store.installedDir(it)!=null }
                    val engine = requireNotNull(tts)
                    val ok = if (helper!=null) engine.mixed(raw,helper,sid,out) { id==previewId }
                    else {
                        val sample = if (selected.id=="melo-zh-en" || selected.id=="matcha-zh-baker")
                            ReadingBook(app).render(raw,selected.id) else previewText
                        engine.synthesize(sample,sid,out) { id==previewId }
                    }
                    if (!ok) error("合成结果为空")
                }
                out
            }
            main.post {
                if (closed || id != previewId || pack !== localPack) {
                    file?.delete()
                    return@post
                }
                result.onFailure {
                    file?.delete()
                    hint.text = "试听失败：${it.message ?: "未知错误"}"
                }.onSuccess { wav ->
                    try {
                        val p = MediaPlayer()
                        player = p
                        previewFile = wav
                        p.setDataSource(wav.absolutePath)
                        p.setOnCompletionListener { mp -> if (player === mp) stopPreview() }
                        p.setOnErrorListener { _, _, _ ->
                            stopPreview()
                            true
                        }
                        p.prepare()
                        p.start()
                        hint.text = "正在试听…"
                    } catch (error: Exception) {
                        stopPreview()
                        hint.text = "试听失败：${error.message ?: "播放错误"}"
                    }
                }
            }
        }
    }

    fun stopPreview() {
        previewId++
        previewCall?.cancel()
        previewCall = null
        candidate?.engine?.stop()
        player?.let { p ->
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        player = null
        previewFile?.delete()
        previewFile = null
    }

    fun dismiss() = dialog.dismiss()
}

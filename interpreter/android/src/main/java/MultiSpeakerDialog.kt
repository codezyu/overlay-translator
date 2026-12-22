package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

// 多人配音设置与试听：模型下载、启用开关、已识别说话人列表（原声试听 / 配音试听 / 手动选音）。
// 不暂停视频；试听在独立 worker 上合成，关闭窗口即释放。
class MultiSpeakerDialog(
    private val activity: Activity,
    private val engine: MultiSpeakerEngine,
    private val output:VoicePlaybackState,
    private val onClose: () -> Unit = {},
) {
    private val app = activity.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val store = SpeakerModelStore(app)
    private val downloads = SpeakerModelDownloads.get(app)
    private val pvStore = VoicePackStore(app)
    private var previewCall: CloudSpeech? = null
    private val previewText = "你好，这是中文配音试听。今天的故事，从这里开始。"
    private var latest: MultiSpeakerState? = null
    private var closed = false
    private var autoChain = false
    private var settingSwitch = false
    private var lastSpeakerSig = ""
    private var lastModelsSig = ""
    @Volatile private var previewToken = 0
    private var previewPlayer: MediaPlayer? = null
    private var previewFile: File? = null
    private var previewTts: SherpaTts? = null
    private var previewPackId: String? = null
    private val modelRows = mutableMapOf<String, ModelRow>()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "multi-speaker-preview").apply { isDaemon = true }
    }

    private class ModelRow(val status: TextView, val action: Button)

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float, color: String, top: Int = 0, bottom: Int = 0) =
        TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(Color.parseColor(color))
            setPadding(0, dp(top), 0, dp(bottom))
        }

    private fun actionButton(text: String, color: String = "#EFF4FF") =
        Button(activity).apply {
            this.text = text
            setAllCaps(false)
            textSize = 14f
            setTextColor(Color.parseColor(color))
            setBackgroundColor(Color.TRANSPARENT)
            setMinimumHeight(dp(40))
            setMinimumWidth(0)
            setPadding(dp(8), 0, dp(8), 0)
        }

    private val settings = actionButton("说话人设置","#6DE3C5")
    private val statusView = label("", 14f, "#EFF4FF")
    private val retryButton = actionButton("重试", "#6DE3C5")
    private val enableSwitch = Switch(activity).apply {
        text = "启用多人配音"
        textSize = 15f
        setTextColor(Color.parseColor("#EFF4FF"))
        setMinimumHeight(dp(48))
    }
    private val activeVoice = label("",14f,"#6DE3C5",6,6)
    private val outputChanged:(PlayingVoice?)->Unit = { playing ->
        activeVoice.text = playing?.let {
            val who = it.role?.let(engine::speakerLabel) ?: "当前配音"
            "$who · "+it.describe(engine::voiceLabel)
        } ?: "等待下一句"
    }
    private val packHint = label("", 13f, "#B3C0D4", top = 4, bottom = 4)
    private val modelsTitle = label("识别模型（独立于音色包，共约 ${formatBytes(SpeakerModelCatalog.totalBytes)}）", 13f, "#9FACBF", top = 12, bottom = 2)
    private val modelsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val modelsAction = actionButton("全部下载")
    private val speakersTitle = label("已识别说话人", 14f, "#EFF4FF", top = 12, bottom = 4)
    private val speakersBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val auditionHint = label("", 13f, "#B3C0D4", top = 6)

    private val page = PlayerPage(activity,"多人配音")
    private val content = page.content
    private val dialog = page.dialog
    private fun rounded(color: String, radius: Int = 12) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(radius).toFloat()
    }
    private fun panel() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16),dp(14),dp(16),dp(14))
        setBackgroundResource(R.drawable.panel)
    }

    private val stateListener: (MultiSpeakerState) -> Unit = { state -> render(state) }

    private val downloadListener: () -> Unit = {
        if (!closed) {
            renderModels()
            renderStatus(latest)
            val sig = modelsSignature()
            if (sig != lastModelsSig) {
                lastModelsSig = sig
                engine.onModelsChanged()
            }
            if (autoChain && !downloads.isBusy()) advanceChain()
        }
    }

    fun show() {
        build()
        dialog.setOnDismissListener {
            closed = true
            voicePicker?.dismiss()
            stopPreview()
            engine.removeListener(stateListener)
            output.remove(outputChanged)
            downloads.removeListener(downloadListener)
            worker.execute {
                runCatching { previewTts?.close() }
                previewTts = null
                previewPackId = null
            }
            worker.shutdown()
            onClose()
        }
        lastModelsSig = modelsSignature()
        downloads.addListener(downloadListener)
        engine.addListener(stateListener)
        output.observe(outputChanged)
        page.show()
    }

    fun dismiss() {
        if (!closed) dialog.dismiss()
    }

    fun onActivityPause() {
        if (!closed) stopPreview()
    }

    private fun build() {
        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        statusRow.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        statusRow.addView(retryButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        retryButton.setOnClickListener { engine.retry() }
        val controls = panel()
        content.addView(controls)
        statusView.textSize = 12f
        statusView.setTextColor(Color.parseColor("#9FACBF"))
        enableSwitch.setOnCheckedChangeListener { _, checked ->
            if (!settingSwitch) engine.setEnabled(checked)
        }
        controls.addView(enableSwitch)
        settings.setOnClickListener { activity.castPage(engine) }
        settings.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        settings.setPadding(0,0,0,0)
        controls.addView(settings,MATCH_PARENT,WRAP_CONTENT)
        controls.addView(statusRow)
        speakersTitle.setTypeface(null,Typeface.BOLD)
        speakersTitle.textSize = 17f
        speakersTitle.setPadding(0,dp(20),0,dp(4))
        content.addView(speakersTitle)
        content.addView(packHint)
        content.addView(activeVoice)
        content.addView(speakersBox)
        content.addView(auditionHint)
        content.addView(modelsTitle)
        content.addView(modelsBox)
        content.addView(modelsAction)
        buildModelRows()
        modelsAction.setOnClickListener {
            val missing = SpeakerModelCatalog.models.filter { store.installedDir(it) == null }
            if (missing.isNotEmpty() && !downloads.isBusy()) {
                autoChain = true
                downloads.start(missing.first())
            }
        }
        renderModels()
    }

    private fun buildModelRows() {
        modelsBox.removeAllViews()
        modelRows.clear()
        for (model in SpeakerModelCatalog.models) {
            val title = label(model.title, 14f, "#EFF4FF", top = 6)
            val desc = label("${model.summary} · ${formatBytes(model.bytes)}", 12f, "#9FACBF")
            val status = label("", 12f, "#6DE3C5", top = 2, bottom = 2)
            val button = actionButton("下载")
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val textBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            textBox.addView(title)
            textBox.addView(desc)
            textBox.addView(status)
            row.addView(textBox, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            modelsBox.addView(row)
            modelRows[model.id] = ModelRow(status, button)
            button.setOnClickListener {
                val state = downloads.state(model)
                when {
                    state.downloading -> downloads.cancel(model)
                    store.installedDir(model) != null -> Unit
                    downloads.isBusy() -> Unit
                    else -> downloads.start(model)
                }
            }
        }
    }

    private fun modelsSignature(): String = SpeakerModelCatalog.models.joinToString(",") {
        if (store.installedDir(it) != null) "1" else "0"
    }

    private fun advanceChain() {
        val missing = SpeakerModelCatalog.models.filter { store.installedDir(it) == null }
        if (missing.isEmpty() || SpeakerModelCatalog.models.any { downloads.state(it).notice != null }) {
            autoChain = false
            return
        }
        downloads.start(missing.first())
    }

    private fun renderModels() {
        val busy = downloads.isBusy()
        var anyMissing = false
        for (model in SpeakerModelCatalog.models) {
            val row = modelRows[model.id] ?: continue
            val state = downloads.state(model)
            val installed = store.installedDir(model) != null
            if (!installed) anyMissing = true
            row.status.text = when {
                state.downloading -> {
                    val percent = if (state.total > 0) (state.done * 100 / state.total).toInt() else 0
                    "下载中 $percent%（${formatBytes(state.done)} / ${formatBytes(state.total)}）"
                }
                state.notice != null -> state.notice
                installed -> "已安装 · ${formatBytes(model.bytes)}"
                else -> "未下载 · ${formatBytes(model.bytes)}"
            }
            row.action.text = when {
                state.downloading -> "取消"
                installed -> "已安装"
                else -> "下载"
            }
            row.action.isEnabled = state.downloading || (!installed && !busy)
        }
        modelsAction.isEnabled = !busy && anyMissing
        modelsAction.text = if (busy) "下载中…" else "全部下载"
    }

    private fun render(state: MultiSpeakerState) {
        if (closed) return
        latest = state
        renderStatus(state)
        if (state.progressOnly) return
        settingSwitch = true
        if (enableSwitch.isChecked != state.enabled) enableSwitch.isChecked = state.enabled
        settingSwitch = false
        val cfg = engine.config
        settings.text = "人数与角色 · ${cfg.summary} · ${cfg.mode.title}  ›"
        val local = cfg.mode != CastMode.GO && cfg.max > 1
        listOf(modelsTitle,modelsBox).forEach { it.visibility = if (local) View.VISIBLE else View.GONE }
        modelsAction.visibility = if (local && !state.modelsInstalled) View.VISIBLE else View.GONE
        speakersTitle.text = "配音角色  ${state.speakers.size}"
        packHint.text = "默认音色 · "+engine.defaultVoiceLabel()+"\n"+when {
            !state.canUse -> "先在「服务配置」添加云端语音服务，或下载本地音色包。"
            local && !state.modelsInstalled -> "下载下方两个识别模型后即可开始区分说话人；视频可继续用默认音色播放。"
            state.lineCount == 0 -> "打开视频后自动分析说话人。"
            else -> "声纹模式下按原声匹配男声或女声。手选后固定，点「自动」恢复匹配。"
        }
        val sig = buildString {
            append(engine.defaultVoiceLabel()).append(state.canUse).append('|').append(state.modelsInstalled).append('|').append(state.defaultSid)
            for (row in state.speakers) {
                append('|').append(row.id).append(',').append(row.lineCount).append(',').append(row.voice)
                append(',').append(row.manual).append(row.label).append(row.warning).append(row.hasSample).append(engine.identity(row.id)).append(engine.extractionStatus(row.id))
            }
        }
        if (sig != lastSpeakerSig) {
            lastSpeakerSig = sig
            buildSpeakers(state)
        }
    }

    private fun renderStatus(state: MultiSpeakerState?) {
        if (closed) return
        val s = state ?: return
        val progressText = s.progress?.let { if (s.status.startsWith("正在")) " ${it}%" else "" }.orEmpty()
        statusView.text = s.status + progressText
        retryButton.visibility = if (s.status.startsWith("声纹不可用") || s.status.contains("AI 分析失败")) View.VISIBLE else View.GONE
    }

    private fun buildSpeakers(state: MultiSpeakerState) {
        speakersBox.removeAllViews()
        if (state.speakers.isEmpty()) {
            speakersBox.addView(label("尚未识别到说话人。开始播放后会自动分析当前视频里的说话人。", 13f, "#9FACBF"))
            return
        }
        for (row in state.speakers) {
            val box = panel()
            val top = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
            val tint = listOf("#76E4C9","#A8BFFF","#FFCA96","#E0B5FD")[row.id % 4]
            top.addView(label((row.id+1).toString().padStart(2,'0'),15f,tint).apply {
                gravity = Gravity.CENTER
                background = rounded("#293648")
                setTypeface(null,Typeface.BOLD)
            },dp(42),dp(42))
            val info = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12),0,0,0)
            }
            info.addView(label(engine.speakerLabel(row.id),17f,"#F3F6FC").apply { setTypeface(null,Typeface.BOLD) })
            val mode = if (row.manual == row.voice && row.manual != null) "手动选音" else "自动选音"
            val type = if (row.manual == row.voice && row.manual != null) null else engine.roleType(row.id)?.title
            info.addView(label(listOfNotNull("${row.lineCount} 句",type,mode).joinToString(" · "),12f,"#A7B6CD",4))
            top.addView(info,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            val others = state.speakers.filter { it.id != row.id }
            if (others.isNotEmpty() && engine.config.types.isEmpty()) {
                top.addView(actionButton("⋯","#ACBDD6").apply {
                    contentDescription = "合并角色"
                    setOnClickListener {
                        AlertDialog.Builder(activity).setTitle("本次播放 · 将${engine.speakerLabel(row.id)}合并到")
                            .setItems(others.map { it.label }.toTypedArray()) { _,i -> engine.merge(row.id,others[i].id) }
                            .setNegativeButton("取消",null).show()
                    }
                },dp(48),dp(44))
            }
            box.addView(top)
            box.addView(label("身份  " + engine.identity(row.id),14f,"#CDDAEC",10,0).apply {
                setLineSpacing(dp(3).toFloat(),1f)
            })
            engine.extractionStatus(row.id).takeIf { it.isNotEmpty() }?.let {
                box.addView(label(it,13f,"#A8BFFF",6))
            }
            val pick = actionButton((row.voice?.let(engine::voiceLabel) ?: "默认 · "+engine.defaultVoiceLabel()) + "   ›").apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                background = rounded("#111B29")
                setPadding(dp(12),dp(10),dp(12),dp(10))
                isEnabled = state.canUse
                contentDescription = "选择模型与音色，$text"
            }
            box.addView(pick,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(12) })
            val match = LinearLayout(activity)
            for ((title,type) in listOf("自动" to null,"男声" to VoiceType.M,"女声" to VoiceType.F)) {
                val btn = actionButton(title).apply {
                    setOnClickListener {
                        stopPreview()
                        if (type == null) engine.assignVoice(row.id,null)
                        else if (!engine.chooseType(row.id,type))
                            android.widget.Toast.makeText(activity,"当前没有可用的${type.title}，请先下载或选择音色",android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                match.addView(btn,LinearLayout.LayoutParams(0,dp(44),1f))
            }
            box.addView(match)
            if (row.warning.isNotEmpty() || row.manual != null && row.manual != row.voice)
                box.addView(label(row.warning.ifEmpty { "原音色不可用，暂用自动分配" },12f,"#FFCA96",6))
            val buttons = LinearLayout(activity)
            val raw = actionButton("试听原声").apply { background = rounded("#293648") }
            val tts = actionButton(if (CloudProvider.from(row.voice?.packId) != null) "云端试听" else "试听配音",tint).apply { background = rounded("#293648") }
            raw.isEnabled = row.hasSample
            raw.alpha = if (row.hasSample) 1f else 0.4f
            tts.isEnabled = row.voice != null
            tts.alpha = if (row.voice != null) 1f else 0.4f
            buttons.addView(raw, LinearLayout.LayoutParams(0,dp(44),1f))
            buttons.addView(tts, LinearLayout.LayoutParams(0,dp(44),1f).apply { leftMargin = dp(10) })
            box.addView(buttons,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(10) })
            speakersBox.addView(box,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(12) })
            if (row.hasSample && PersonalVoices.available && engine.personal(row.id)==null) box.addView(actionButton("提取原声到音色库").apply {
                setOnClickListener {
                    isEnabled = false
                    engine.extractPersonal(row.id,false) { message ->
                        isEnabled = true
                        android.widget.Toast.makeText(activity,message,android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            })
            raw.setOnClickListener { auditionOriginal(row.id) }
            tts.setOnClickListener { auditionTts(row) }
            pick.setOnClickListener { pickVoice(row) }
        }
    }

    private var voicePicker: AlertDialog? = null
    private var pickerHint: TextView? = null
    private val previewHint get() = pickerHint ?: auditionHint

    private fun pickVoice(row: SpeakerRow, showAll:Boolean=false) {
        stopPreview()
        auditionHint.text = ""
        val options = mutableListOf<Pair<String, RoleVoice?>>("恢复自动分配" to null)
        val packs = engine.availablePacks()
        val ids = packs.map { it.id }.toSet()
        val groups = VoiceDisplay.groups(PersonalVoices.records.filter { it.id in ids },row.manual?.packId)
        val visible = groups.map { group -> group.find { it.id==row.manual?.packId } ?: group.first() }
        for (pack in packs) {
            if (pack.kind==VoicePackKind.ZONOS && !showAll && visible.none { it.id==pack.id }) continue
            if (pack.voices.isEmpty()) {
                repeat(pack.speakers) { sid ->
                    val voice = RoleVoice(pack.id, sid)
                    val label = voice.label() + if (voice==row.voice) "  "+VoiceDisplay.ACTIVE else ""
                    options.add(label to voice)
                }
            } else {
                for ((group, voices) in pack.voiceGroups()) {
                    for (voice in voices) {
                        options.add("${pack.title} · $group · ${voice.name}" to RoleVoice(pack.id, voice.sid))
                    }
                }
            }
        }
        for (cloud in engine.availableClouds()) {
            for (voice in requireNotNull(cloud.kind.tts).voices) {
                options.add("云端 · ${cloud.name} · ${voice.label}" to cloud.role(voice))
            }
        }
        val initial = options.indexOfFirst { it.second == row.manual }
        val expand = if (groups.any { it.size>1 }) options.size else -1
        if (expand>=0) options.add((if (showAll) "收起其他版本" else "查看其他版本") to null)
        var pending = row.manual
        val hint = TextView(activity).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            textSize = 14f
            text = row.voice?.let { "当前 · " + engine.voiceLabel(it) } ?: "选择音色后可试听"
        }
        val details = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(hint)
            if (PersonalVoices.available) addView(TextView(activity).apply {
                text = "本视频提取的音色可直接选。其他视频的音色请先收藏。默认使用个人音色时，自动匹配也会从已收藏的男女声中选择。"
                textSize = 13f
                setPadding(dp(24),0,dp(24),dp(10))
            })
        }
        val picker = AlertDialog.Builder(activity)
            .setTitle("说话人 ${row.id + 1} · 选择音色")
            .setSingleChoiceItems(options.map { it.first }.toTypedArray(), initial) { dialog, index ->
                stopPreview()
                if (index==expand) {
                    dialog.dismiss()
                    activity.window.decorView.post { if (!closed) pickVoice(row,!showAll) }
                    return@setSingleChoiceItems
                }
                pending = options[index].second
                hint.text = if (pending == null) "确认后由系统自动分配" else "确认后固定使用此音色"
                val alert = dialog as AlertDialog
                alert.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = pending != null
                alert.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
            }
            .setView(details)
            .setNeutralButton("试听", null)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认使用") { _, _ ->
                if (!closed) engine.assignVoice(row.id, pending)
            }.create()
        voicePicker = picker
        pickerHint = hint
        picker.setOnDismissListener {
            stopPreview()
            pickerHint = null
            voicePicker = null
        }
        picker.show()
        picker.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = initial >= 0
        picker.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
            isEnabled = initial >= 0 && pending != null
            setOnClickListener {
                if (!closed) pending?.let { auditionTts(row.copy(voice = it)) }
            }
        }
    }

    private fun auditionOriginal(speakerId: Int) {
        stopPreview()
        val samples = engine.sample(speakerId)
        if (samples == null || samples.isEmpty()) {
            auditionHint.text = "暂无该说话人的原声样本"
            return
        }
        val token = previewToken
        auditionHint.text = "正在准备原声…"
        worker.execute {
            if (closed) return@execute
            val out = runCatching { File.createTempFile("speaker-raw-", ".wav", app.cacheDir) }.getOrNull()
            val ok = out != null && runCatching {
                writeWavMono16k(out, samples)
                true
            }.getOrDefault(false)
            main.post {
                if (closed || token != previewToken) {
                    out?.delete()
                    return@post
                }
                val wav = if (out != null && ok) out else null
                if (wav == null) {
                    out?.delete()
                    auditionHint.text = "原声试听准备失败"
                    return@post
                }
                playFile(wav, "正在播放说话人 ${speakerId + 1} 的原声…")
            }
        }
    }

    private fun auditionTts(row: SpeakerRow) {
        val selected = row.voice ?: return
        val cloud = engine.availableClouds().find { it.engine == selected.packId }
        stopPreview()
        val token = previewToken
        val sid = selected.sid
        val line = engine.lineTextForSpeaker(row.id)?.let { if (it.length > 60) it.take(60) else it } ?: previewText
        if (cloud != null) {
            val call = CloudSpeech()
            previewCall = call
            previewHint.text = "正在请求 " + cloud.name + "…"
            worker.execute {
                val out = runCatching { File.createTempFile("role-preview-", ".wav", app.cacheDir) }.getOrNull()
                val result = runCatching {
                    if (out == null) throw CloudSpeechError("无法创建试听文件")
                    call.render(cloud,sid,percentReading(medicalReading(line)),out)
                    out
                }
                main.post {
                    if (closed || token != previewToken) { out?.delete(); return@post }
                    result.onSuccess { file -> playFile(file,"正在试听 · " + engine.voiceLabel(selected)) }
                        .onFailure {
                            out?.delete()
                            previewHint.text = (it as? CloudSpeechError)?.message ?: "配音试听失败"
                        }
                }
            }
            return
        }
        val pack = VoicePackCatalog.byId(selected.packId) ?: return
        previewHint.text = "正在加载音色并合成试听…"
        worker.execute {
            if (closed) return@execute
            val dir = pvStore.installedDir(pack)
            if (dir == null) {
                main.post { if (!closed && token == previewToken) previewHint.text = "音色包不可用，请重新下载" }
                return@execute
            }
            val tts = runCatching {
                if (previewTts == null || previewPackId != pack.id) {
                    runCatching { previewTts?.close() }
                    previewTts = null
                    SherpaTts(pack, dir).also {
                        previewTts = it
                        previewPackId = pack.id
                    }
                } else previewTts!!
            }.getOrNull()
            if (tts == null) {
                main.post { if (!closed && token == previewToken) previewHint.text = "本地音色加载失败，无法试听" }
                return@execute
            }
            val out = runCatching { File.createTempFile("speaker-tts-", ".wav", app.cacheDir) }.getOrNull()
            val ok = out != null && runCatching { tts.synthesize(ReadingBook(app).render(line,pack.id), sid, out) { token == previewToken } }.getOrDefault(false)
            main.post {
                if (closed || token != previewToken) {
                    out?.delete()
                    return@post
                }
                val wav = if (out != null && ok) out else null
                if (wav == null) {
                    out?.delete()
                    previewHint.text = "配音试听失败：无法生成音频"
                } else {
                    playFile(wav, "正在试听 · ${selected.label()}…")
                }
            }
        }
    }

    private fun playFile(file: File, message: String) {
        stopPreview()
        val token = ++previewToken
        runCatching {
            val mp = MediaPlayer()
            previewPlayer = mp
            previewFile = file
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { player ->
                if (previewPlayer === player && token == previewToken) {
                    stopPreview()
                    previewHint.text = "试听结束"
                }
            }
            mp.setOnErrorListener { _, _, _ ->
                stopPreview()
                previewHint.text = "试听播放失败"
                true
            }
            mp.prepare()
            mp.start()
            previewHint.text = message
        }.onFailure {
            stopPreview()
            previewHint.text = "试听播放失败：${it.message ?: "播放错误"}"
        }
    }

    private fun stopPreview() {
        previewToken++
        previewCall?.cancel()
        previewCall = null
        previewPlayer?.let { p ->
            runCatching { if (p.isPlaying) p.stop() }
            runCatching { p.release() }
        }
        previewPlayer = null
        previewFile?.delete()
        previewFile = null
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    }
}

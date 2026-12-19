package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.graphics.Typeface
import android.view.ViewGroup.LayoutParams.*
import android.widget.*

enum class Recognition(val label: String) {
    OFF("关闭 · 只用字幕"), SENSE("本机 SenseVoice"), WHISPER("本机 Whisper Tiny"), CLOUD("阿里云 Qwen3-ASR-Flash")
}
enum class TextService(val label: String) {
    OFF("不翻译"), GO("OpenCode Go"), LOCAL("本机模型服务"), CUSTOM("自定义接口")
}

data class DubbingOptions(
    val recognition: Recognition = Recognition.OFF,
    val service: TextService = TextService.OFF,
    val model: String = "",
    val endpoint: String = "",
    val workspace: String = "",
    val polish: Boolean = false,
    val waitAll: Boolean = false,
    val audioKey: String = "",
    val textKey: String = "",
    val profiles: Map<TextService,ServiceProfile> = emptyMap(),
    val split: AnalysisMode = AnalysisMode.OFF,
    val tone: AnalysisMode = AnalysisMode.OFF,
    val splitModel: String = "",
    val toneModel: String = "",
    val prompts: Map<PromptTask,PromptProfile> = emptyMap(),
    val review: ReviewMode = ReviewMode.AUTO, val reviewModel: String = "",
    val routes: TaskRoutes = TaskRoutes(), val accounts: Map<PromptTask,ServiceProfile> = emptyMap(),
    val goEffort: String = "", val goDefault: String = "",
    val quickDubbing: Boolean = false
) {
    val analyzing get() = split != AnalysisMode.OFF || tone == AnalysisMode.GO
    val goProfile get() = if (service == TextService.GO) ServiceProfile(model,textKey,goEffort,goDefault.ifBlank { model })
        else profiles[TextService.GO] ?: ServiceProfile("","")
    fun account(task: PromptTask) = accounts[task] ?: goProfile
    fun sharesTranslation(task: PromptTask) = service == TextService.GO &&
        routes.id(task) == routes.translation && account(task).key == textKey
    fun routeTag(task: PromptTask): String = routes.id(task).takeUnless {
        it.isBlank() || it.startsWith("legacy-")
    }?.let { "@$it" }.orEmpty() + account(task).effort.let { if (it.isBlank()) "" else "#$it" } +
        if (quickFor(task)) "#quick" else ""
    val reviewId get() = reviewModel.ifBlank { account(PromptTask.REVIEW).model }
    val reviewEnabled get() = review == ReviewMode.GO || review == ReviewMode.AUTO && service == TextService.GO
    val sentenceId get() = splitModel.ifBlank { account(PromptTask.SPLIT).model }
    val toneId get() = toneModel.ifBlank { account(PromptTask.TONE).model }
    override fun toString() = "DubbingOptions($recognition, $service, <redacted>)"
    fun textUrl(): String = when (service) {
        TextService.GO -> "$GO_ROOT/openai/v1/chat/completions"
        TextService.LOCAL -> "http://127.0.0.1:8080/v1/chat/completions"
        TextService.CUSTOM -> endpoint.also {
            val uri = java.net.URI(it)
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null)
        }
        TextService.OFF -> error("请在「字幕与翻译选项」中选择翻译服务")
    }
}

fun Activity.dubbingSettings(old: DubbingOptions, save: (DubbingOptions) -> Unit) {
    val page = PlayerPage(this,"字幕与翻译选项")
    val services = DubbingPreferences(this).directory()
    val content = page.content
    fun dp(n: Int) = page.dp(n)
    var group = content
    fun section(title: String, note: String) {
        group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.panel)
            setPadding(dp(16),dp(16),dp(16),dp(14))
        }
        content.addView(group,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(14) })
        group.addView(page.text(title,17f,"#F5F8FF").apply { setTypeface(null,Typeface.BOLD) })
        group.addView(page.text(note,13f).apply { setPadding(0,dp(6),0,dp(8)) })
    }
    fun label(value: String) = page.text(value,13f).apply {
        setPadding(0,dp(8),0,dp(4)); group.addView(this)
    }
    fun select(items: List<String>, index: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@dubbingSettings, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(index)
        minimumHeight = dp(52)
        group.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    fun field(title: String, initial: String) = EditText(this).apply {
        hint = title
        setSingleLine()
        setText(initial)
        group.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    fun message(value: String) = Toast.makeText(this,value,Toast.LENGTH_LONG).show()
    val presets = page.action("使用常用方案  ▾").apply {
        setBackgroundResource(R.drawable.button)
        content.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    val promptDraft = old.prompts.toMutableMap()
    if (services.prompts.isNotEmpty()) {
        content.addView(page.action("编辑任务提示词　›").apply {
            setOnClickListener { promptPages(promptDraft,services.prompts) }
        },MATCH_PARENT,WRAP_CONTENT)
    }
    val picker = GoPicker(page)
    fun List<ServiceConfig>.names() = map { it.name }
    fun List<ServiceConfig>.index(id: String) = indexOfFirst { it.id == id } + 1
    section("翻译","这里只选择已保存的文本服务。账号和密钥请在首页「服务配置」中管理。")
    val texts = services.texts
    if (texts.isEmpty()) group.visibility = View.GONE
    val text = select(listOf("不翻译") + texts.names(),texts.index(old.routes.translation))
    val translationModel = field("模型 ID · 留空使用配置默认值",old.routes.translationModel)
    val translationPicker = picker.button(group,translationModel)
    val quick = CheckBox(this).apply {
        this.text = "快速配音"
        isChecked = old.quickDubbing
        setTextColor(android.graphics.Color.parseColor("#F5F8FF"))
        minHeight = dp(48)
        group.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    val quickHint = label("普通 Flash 直接回答，减少等待。翻译、断句和语气按原配置执行，复杂语境可能有误。关闭后恢复原推理强度。")
    val followTranslation = page.action("断句和语气跟随翻译模型").apply {
        group.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    val polish = CheckBox(this).apply {
        this.text = "也为中文字幕补标点"
        isChecked = old.polish
        minHeight = dp(48)
        group.addView(this)
    }
    section("语音识别","没有字幕时识别视频中的人声。已有字幕时跳过。")
    val store = SpeakerModelStore(this)
    fun installedModes() = services.recognitionModes(store.installedDir(AsrModels.sense) != null,
        store.installedDir(AsrModels.whisper) != null)
    var modes = installedModes()
    val asr = select(modes.map { it.label },modes.indexOf(old.recognition).coerceAtLeast(0))
    fun currentRecognition() = modes.getOrNull(asr.selectedItemPosition) ?: Recognition.OFF
    val cloudInfo = label("北京地域 · 百炼配置")
    val audioProfile = select(listOf("选择语音识别配置") + services.asr.names(),
        services.asr.index(old.routes.recognition))
    val required = label("")
    val manage = page.action("管理全部识别模型").apply { group.addView(this) }
    var showAll = false
    val downloads = SpeakerModelDownloads.get(this)
    val updates = AsrModels.all.map { model ->
        val button = page.action("").apply {
            setBackgroundResource(R.drawable.button)
            textSize = 14f
        }
        group.addView(button,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(6) })
        button.setOnClickListener {
            when {
                downloads.state(model).downloading -> downloads.cancel(model)
                store.installedDir(model) != null -> AlertDialog.Builder(this)
                    .setMessage("删除 ${model.title}？").setPositiveButton("删除") { _, _ -> downloads.delete(model) }
                    .setNegativeButton("取消", null).show()
                downloads.isBusy() -> Toast.makeText(this,"请等待当前下载完成",Toast.LENGTH_SHORT).show()
                else -> downloads.start(model)
            }
        }
        fun refresh() {
            val mode = currentRecognition()
            val relevant = when (model) {
                AsrModels.vad -> mode != Recognition.OFF
                AsrModels.sense -> mode == Recognition.SENSE
                else -> mode == Recognition.WHISPER
            }
            val s = downloads.state(model)
            button.visibility = if (showAll || relevant || s.downloading) View.VISIBLE else View.GONE
            val action = when {
                s.downloading -> "取消 · ${s.done * 100 / model.bytes}%"
                store.installedDir(model) != null -> "已安装 · 管理"
                else -> "下载 ${(model.bytes + 999999)/1000000} MB " + s.notice.orEmpty()
            }
            button.text = "${model.title} · $action"
        }
        ::refresh
    }
    val refresh: () -> Unit = {
        val available = installedModes()
        if (available != modes) {
            val current = currentRecognition()
            modes = available
            asr.adapter = ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,modes.map { it.label })
            asr.setSelection(modes.indexOf(current).coerceAtLeast(0))
        }
        asr.visibility = if (modes.size > 1) View.VISIBLE else View.GONE
        presets.visibility = if (services.presets(modes).size > 1) View.VISIBLE else View.GONE
        val mode = currentRecognition()
        val cloud = mode == Recognition.CLOUD
        listOf(cloudInfo,audioProfile).forEach { it.visibility = if (cloud) View.VISIBLE else View.GONE }
        val models = when(mode) {
            Recognition.OFF -> emptyList()
            Recognition.CLOUD -> listOf(AsrModels.vad)
            Recognition.SENSE -> listOf(AsrModels.vad,AsrModels.sense)
            Recognition.WHISPER -> listOf(AsrModels.vad,AsrModels.whisper)
        }
        val missing = models.filter { store.installedDir(it) == null }
        required.text = when {
            modes.size == 1 -> "下载识别模型后，即可在这里选择。"
            models.isEmpty() -> "无字幕时只播放原视频。"
            missing.isNotEmpty() -> "还需下载 " + missing.joinToString("、") { it.title }
            cloud -> "人声检测已就绪。识别时会上传人声音频。"
            else -> "识别模型已就绪，可在手机上离线识别。"
        }
        manage.text = if (showAll) "收起其他模型" else "管理全部识别模型"
        updates.forEach { it() }
    }
    manage.setOnClickListener { showAll = !showAll; refresh() }
    asr.onItemSelectedListener = object: AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = refresh()
    }
    refresh()

    val go = services.go
    fun goSelector(task: PromptTask) = select(listOf("") + go.names(),go.index(old.routes.go[task].orEmpty()))
    fun Spinner.updateGoChoices(follow: Boolean, optional: Boolean = false) {
        val first = when {
            follow -> "跟随翻译的 Go 配置"
            optional -> "不使用"
            else -> "选择文本配置"
        }
        if (adapter.getItem(0) == first) return
        val index = selectedItemPosition
        adapter = ArrayAdapter(this@dubbingSettings,android.R.layout.simple_spinner_dropdown_item,listOf(first) + go.names())
        setSelection(index.coerceAtLeast(0))
    }
    fun goSection(title: String, note: String) {
        section(title,note)
        if (go.isEmpty()) group.visibility = View.GONE
    }
    goSection("识别纠错","遇到明显重复的转写时，让文本模型复核。")
    val review = select(ReviewMode.entries.map { it.label },old.review.ordinal)
    val reviewGo = goSelector(PromptTask.REVIEW)
    val reviewField = field("纠错模型 ID · 可选",old.reviewModel)
    val reviewPicker = picker.button(group,reviewField)

    section("断句",if (go.isEmpty()) "按标点和停顿整理字幕，无需联网。"
        else "与翻译使用同一份 Go 配置和模型时，一次请求完成两项任务。")
    val splits = services.splitModes
    val split = select(splits.map { it.label },splits.indexOf(old.split).coerceAtLeast(0))
    fun currentSplit() = splits.getOrNull(split.selectedItemPosition) ?: AnalysisMode.OFF
    val splitGo = goSelector(PromptTask.SPLIT)
    val sentenceField = field("断句模型 ID · 可选",old.splitModel)
    val sentencePicker = picker.button(group,sentenceField)

    goSection("语气与节奏","分析语气、停顿和语速。与断句选用相同的配置和模型时，自动合并请求。")
    val tone = select(listOf("关闭","OpenCode Go"),if (old.tone == AnalysisMode.GO) 1 else 0)
    val toneGo = goSelector(PromptTask.TONE)
    val toneField = field("语气模型 ID · 可选",old.toneModel)
    val tonePicker = picker.button(group,toneField)

    goSection("说话人分析","仅在「多人配音」启用 AI 时使用。人物数量和角色模型可在说话人设置中调整。")
    val castGo = goSelector(PromptTask.CAST)

    fun visible(on: Boolean, vararg views: View) {
        for (v in views) v.visibility = if (on) View.VISIBLE else View.GONE
    }
    fun showQuick() {
        val config = texts.getOrNull(text.selectedItemPosition-1)
        val model = translationModel.text.toString().trim().ifBlank { config?.model.orEmpty() }
        visible(config?.kind == ServiceKind.GO && model == QUICK_FLASH,quick,quickHint)
    }
    translationModel.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {}
        override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) = showQuick()
    })
    fun update() {
        val config = texts.getOrNull(text.selectedItemPosition-1)
        val useGo = config?.kind == ServiceKind.GO
        listOf(reviewGo,splitGo,toneGo).forEach { it.updateGoChoices(useGo) }
        castGo.updateGoChoices(useGo,optional = true)
        visible(config != null,translationModel,polish)
        visible(useGo,translationPicker)
        showQuick()
        visible(useGo && (currentSplit() == AnalysisMode.GO || tone.selectedItemPosition == 1),followTranslation)
        translationModel.hint = "默认模型 · " + config?.model.orEmpty()
        val mode = ReviewMode.entries[review.selectedItemPosition]
        val correction = mode == ReviewMode.GO || mode == ReviewMode.AUTO && useGo
        visible(correction,reviewField,reviewPicker)
        visible(mode == ReviewMode.GO,reviewGo)
        visible(currentSplit() == AnalysisMode.GO,splitGo,sentenceField,sentencePicker)
        visible(tone.selectedItemPosition == 1,toneGo,toneField,tonePicker)
    }
    var lastText = text.selectedItemPosition
    val listener = object: AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            if (lastText != text.selectedItemPosition) {
                translationModel.text.clear()
                lastText = text.selectedItemPosition
            }
            update()
        }
    }
    listOf(text,review,split,tone).forEach { it.onItemSelectedListener = listener }
    followTranslation.setOnClickListener {
        if (currentSplit() == AnalysisMode.GO) {
            splitGo.setSelection(0)
            sentenceField.text.clear()
        }
        if (tone.selectedItemPosition == 1) {
            toneGo.setSelection(0)
            toneField.text.clear()
        }
        message("已清除断句和语气的独立 Go 选择，保存后生效")
    }
    update()
    fun chooseAccount(title: String, items: List<ServiceConfig>, apply: (ServiceConfig?) -> Unit) {
        if (items.size <= 1) return apply(items.singleOrNull())
        AlertDialog.Builder(this).setTitle(title).setItems(items.names().toTypedArray()) { _,i ->
            apply(items[i])
        }.show()
    }
    presets.setOnClickListener {
        val choices = services.presets(modes)
        AlertDialog.Builder(this).setTitle("选择常用方案").setItems(choices.map { it.title }.toTypedArray()) { _,i ->
            val preset = choices[i]
            val translators = texts.filter { it.kind.text == preset.service }
            val recognizers = if (preset.recognition == Recognition.CLOUD) services.asr else emptyList()
            chooseAccount("选择翻译配置",translators) { translator ->
                chooseAccount("选择识别配置",recognizers) { recognizer ->
                    review.setSelection(ReviewMode.AUTO.ordinal)
                    split.setSelection(if (preset == TaskPreset.SUBTITLES) 0 else splits.indexOf(AnalysisMode.RULE))
                    tone.setSelection(0)
                    asr.setSelection(modes.indexOf(preset.recognition).coerceAtLeast(0))
                    audioProfile.setSelection(services.asr.index(recognizer?.id.orEmpty()))
                    text.setSelection(texts.index(translator?.id.orEmpty()))
                    update()
                    refresh()
                }
            }
        }.show()
    }

    section("开始配音","边分析边播放能更早开播。等待全片可减少中途停顿。")
    val wait = select(listOf("边分析边播放","等待全片分析完成"),if (old.waitAll) 1 else 0)
    group = content
    label(if (texts.any { it.kind != ServiceKind.LOCAL } || services.asr.isNotEmpty())
        "启用云端后会按需发送音频或字幕，可能计费。修改后重新打开当前视频生效。"
        else "修改后重新打开当前视频生效。")
    val dialog = page.dialog
    content.addView(page.action("恢复任务默认值").apply {
        setTextColor(android.graphics.Color.parseColor("#B3C0D4"))
        setOnClickListener {
            AlertDialog.Builder(this@dubbingSettings).setMessage("重置字幕任务选项？服务配置、密钥、提示词和下载内容都会保留。")
                .setNegativeButton("取消",null).setPositiveButton("重置") { _, _ ->
                    save(DubbingOptions(prompts = old.prompts))
                    dialog.dismiss()
                }.show()
        }
    })
    page.end.visibility = View.VISIBLE
    page.end.text = "保存"
    page.end.setOnClickListener {
        val translation = texts.getOrNull(text.selectedItemPosition-1)
        val recognition = currentRecognition()
        val asrConfig = services.asr.getOrNull(audioProfile.selectedItemPosition-1)
        val reviewMode = if (go.isEmpty()) ReviewMode.OFF else ReviewMode.entries[review.selectedItemPosition]
        val splitMode = currentSplit()
        val toneMode = if (go.isNotEmpty() && tone.selectedItemPosition == 1) AnalysisMode.GO else AnalysisMode.OFF
        val accounts = mutableMapOf<PromptTask,String>()
        fun bind(task: PromptTask, picker: Spinner) {
            go.getOrNull(picker.selectedItemPosition-1)?.let { accounts[task] = it.id }
        }
        if (reviewMode == ReviewMode.GO) bind(PromptTask.REVIEW,reviewGo)
        if (splitMode == AnalysisMode.GO) bind(PromptTask.SPLIT,splitGo)
        if (toneMode == AnalysisMode.GO) bind(PromptTask.TONE,toneGo)
        bind(PromptTask.CAST,castGo)
        if (recognition == Recognition.CLOUD && asrConfig == null)
            return@setOnClickListener message("请选择阿里云识别配置")
        translation?.problem()?.let { return@setOnClickListener message("请到服务配置检查「" + translation.name + "」 · " + it) }
        val routes = TaskRoutes(translation?.id.orEmpty(),
            if (recognition == Recognition.CLOUD) asrConfig?.id.orEmpty() else "",
            if (translation == null) "" else translationModel.text.toString().trim(),accounts)
        val choice = services.resolve(DubbingOptions(recognition = recognition,
            polish = translation != null && polish.isChecked, waitAll = wait.selectedItemPosition == 1,
            quickDubbing = quick.isChecked && quick.visibility == View.VISIBLE,
            split = splitMode,tone = toneMode,splitModel = sentenceField.text.toString().trim(),
            toneModel = toneField.text.toString().trim(), prompts = promptDraft.toMap(),
            review = reviewMode,reviewModel = reviewField.text.toString().trim(),routes = routes))
        val models = buildMap {
            if (reviewMode == ReviewMode.GO || choice.reviewEnabled) put(PromptTask.REVIEW,choice.reviewId)
            if (splitMode == AnalysisMode.GO) put(PromptTask.SPLIT,choice.sentenceId)
            if (toneMode == AnalysisMode.GO) put(PromptTask.TONE,choice.toneId)
        }
        for ((task,id) in models) {
            if (choice.account(task).key.isBlank() || id.isBlank())
                return@setOnClickListener message("请为「" + task.title + "」选择可用的 Go 配置和模型")
        }
        save(choice)
        dialog.dismiss()
    }
    downloads.addListener(refresh)
    dialog.setOnDismissListener { downloads.removeListener(refresh) }
    page.show()
}

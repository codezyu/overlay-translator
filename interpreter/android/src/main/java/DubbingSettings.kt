package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.graphics.Typeface
import android.view.ViewGroup.LayoutParams.*
import android.text.InputType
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
    val review: ReviewMode = ReviewMode.AUTO, val reviewModel: String = ""
) {
    val analyzing get() = split != AnalysisMode.OFF || tone == AnalysisMode.GO
    val goProfile get() = if (service == TextService.GO) ServiceProfile(model,textKey)
        else profiles[TextService.GO] ?: ServiceProfile("","")
    val reviewId get() = reviewModel.ifBlank { goProfile.model }
    val reviewEnabled get() = review == ReviewMode.GO || review == ReviewMode.AUTO && service == TextService.GO
    val sentenceId get() = splitModel.ifBlank { goProfile.model }
    val toneId get() = toneModel.ifBlank { goProfile.model }
    override fun toString() = "DubbingOptions($recognition, $service, <redacted>)"
    fun textUrl(): String = when (service) {
        TextService.GO -> "$GO_ROOT/openai/v1/chat/completions"
        TextService.LOCAL -> "http://127.0.0.1:8080/v1/chat/completions"
        TextService.CUSTOM -> endpoint.also {
            val uri = java.net.URI(it)
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null)
        }
        TextService.OFF -> error("请在 AI 配音中选择翻译服务")
    }
}

// Each service owns a separate key. Changing a custom destination clears its old token.
fun Activity.dubbingSettings(old: DubbingOptions, save: (DubbingOptions) -> Unit) {
    val page = PlayerPage(this,"字幕与配音")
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
    fun field(title: String, initial: String, secret: Boolean = false) = EditText(this).apply {
        hint = title
        setSingleLine()
        if (secret) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
        }
        setText(initial)
        group.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    val presets = page.action("选择常用方案  ▾").apply {
        setBackgroundResource(R.drawable.button)
        content.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    val promptDraft = old.prompts.toMutableMap()
    content.addView(page.action("提示词　·　纠错、翻译、角色、断句与语气　›").apply {
        setOnClickListener { promptPages(promptDraft) }
    },MATCH_PARENT,WRAP_CONTENT)
    section("外语字幕怎么读？","有中文字幕时直接朗读。只有外语字幕时，用这里的服务翻译成中文。")
    val translation = group
    section("没有字幕怎么办？","选一个语音识别方式。已有字幕的视频会自动跳过这一步。")
    val asr = select(Recognition.values().map { it.label }, old.recognition.ordinal)
    val cloudInfo = label("阿里云北京工作空间 ID 和密钥")
    val workspace = field("Workspace ID", old.workspace)
    val audioKey = field("阿里云 API Key", old.audioKey, true)
    val required = label("")
    val manage = page.action("管理全部识别模型").apply { group.addView(this) }
    var showAll = false
    val downloads = SpeakerModelDownloads.get(this)
    val store = SpeakerModelStore(this)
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
            val mode = Recognition.values()[asr.selectedItemPosition]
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
        val mode = Recognition.values()[asr.selectedItemPosition]
        val cloud = mode == Recognition.CLOUD
        listOf(cloudInfo,workspace,audioKey).forEach { it.visibility = if (cloud) View.VISIBLE else View.GONE }
        val models = when(mode) {
            Recognition.OFF -> emptyList()
            Recognition.CLOUD -> listOf(AsrModels.vad)
            Recognition.SENSE -> listOf(AsrModels.vad,AsrModels.sense)
            Recognition.WHISPER -> listOf(AsrModels.vad,AsrModels.whisper)
        }
        val missing = models.filter { store.installedDir(it) == null }
        required.text = when {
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
    group = translation
    val text = select(TextService.values().map { it.label }, old.service.ordinal)
    val profiles = old.profiles + (old.service to ServiceProfile(old.model,old.textKey))
    val fields = listOf(TextService.GO,TextService.LOCAL,TextService.CUSTOM).associateWith { service ->
        val title = label(when (service) {
            TextService.GO -> "填写 OpenCode Go 账号可用的模型 ID 和密钥。"
            TextService.LOCAL -> "需在手机上自行启动兼容服务，地址为 127.0.0.1:8080。"
            else -> "填写兼容 OpenAI 的模型名、密钥和完整请求地址。"
        })
        val model = field("模型 ID", profiles[service]?.model.orEmpty())
        val key = field("API Key", profiles[service]?.key.orEmpty(),true)
        Triple(title,model,key)
    }
    val picker = GoPicker(page)
    val go = fields.getValue(TextService.GO)
    val translationPicker = picker.button(group,go.second)
    val testGo = page.action("测试 Go 默认模型 · 调用 1 次").apply {
        group.addView(this)
        setOnClickListener {
            val id = go.second.text.toString().trim()
            val token = go.third.text.toString().trim()
            if (id.isEmpty() || token.isEmpty()) {
                Toast.makeText(this@dubbingSettings,"请先填写 Go 默认模型和密钥",Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isEnabled = false
            this.text = "正在测试…"
            Thread {
                val test = DubbingOptions(service=TextService.GO,model=id,textKey=token)
                val result = runCatching { DubbingApi(test) { false }.checkGo(id) }
                runOnUiThread {
                    if (!page.dialog.isShowing || isDestroyed) return@runOnUiThread
                    isEnabled = true
                    this.text = "测试 Go 默认模型 · 调用 1 次"
                    val failure = result.exceptionOrNull()
                    val message = when (failure) {
                        null -> "连接成功 · $id"
                        is IllegalStateException -> failure.message ?: "模型不可用"
                        else -> "连接失败，请检查网络或模型 ID"
                    }
                    Toast.makeText(this@dubbingSettings,message,Toast.LENGTH_LONG).show()
                }
            }.start()
        }
    }
    val url = field("自定义 HTTPS 完整对话地址", old.endpoint)
    url.addTextChangedListener(object: android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            fields.getValue(TextService.CUSTOM).third.text.clear()
        }
        override fun afterTextChanged(s: android.text.Editable?) {}
    })
    section("语音识别纠错","发现单句内明显重复时，用上下文和可用的第二份识别结果让 Go 复核。只发送文字，按异常段额外调用。已有字幕不受影响。")
    val review = select(ReviewMode.values().map { it.label },old.review.ordinal)
    val reviewField = field("纠错模型 ID · 留空用 Go 默认模型",old.reviewModel)
    val reviewPicker = picker.button(group,reviewField)
    section("怎么断句？","翻译与断句使用同一 Go 模型时，新字幕会合并请求。已有译文只需断句。规则模式不调用云端。")
    val split = select(AnalysisMode.values().map { it.label },old.split.ordinal)
    val sentenceField = field("断句模型 ID · 留空用 Go 默认模型",old.splitModel)
    val sentencePicker = picker.button(group,sentenceField)
    section("语气与节奏","分析疑问、强调和停顿。播放时按句调整语速，音色仍由你选择。")
    val tone = select(listOf("关闭","OpenCode Go"),if (old.tone == AnalysisMode.GO) 1 else 0)
    val toneField = field("语气模型 ID · 留空用 Go 默认模型",old.toneModel)
    val tonePicker = picker.button(group,toneField)
    group = translation
    fun showService(service: TextService) {
        val useSplit = split.selectedItemPosition == AnalysisMode.GO.ordinal
        val useTone = tone.selectedItemPosition == 1
        val useReview = review.selectedItemPosition == ReviewMode.GO.ordinal ||
            review.selectedItemPosition == ReviewMode.AUTO.ordinal && service == TextService.GO
        val needsGo = service == TextService.GO || useSplit || useTone || useReview
        for (view in listOf(reviewField,reviewPicker)) view.visibility = if (useReview) View.VISIBLE else View.GONE
        for ((type, controls) in fields) {
            val visible = if (type == TextService.GO) needsGo else service == type
            val visibility = if (visible) View.VISIBLE else View.GONE
            controls.first.visibility = visibility
            controls.second.visibility = visibility
            controls.third.visibility = if (type == TextService.LOCAL) View.GONE else visibility
        }
        go.first.text = "OpenCode Go · 共用一个密钥。默认模型用于 Go 翻译，也可供断句和语气分析使用。"
        go.second.hint = "Go 默认模型 ID"
        translationPicker.visibility = if (needsGo) View.VISIBLE else View.GONE
        testGo.visibility = translationPicker.visibility
        for (view in listOf(sentenceField,sentencePicker)) view.visibility = if (useSplit) View.VISIBLE else View.GONE
        for (view in listOf(toneField,tonePicker)) view.visibility = if (useTone) View.VISIBLE else View.GONE
        url.visibility = if (service == TextService.CUSTOM) View.VISIBLE else View.GONE
    }
    showService(old.service)
    val modeListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            showService(TextService.values()[text.selectedItemPosition])
        }
    }
    review.onItemSelectedListener = modeListener
    split.onItemSelectedListener = modeListener
    tone.onItemSelectedListener = modeListener
    presets.setOnClickListener {
        val choices = listOf(
            Recognition.OFF to TextService.OFF,
            Recognition.SENSE to TextService.LOCAL,
            Recognition.SENSE to TextService.GO,
            Recognition.CLOUD to TextService.GO
        )
        AlertDialog.Builder(this).setTitle("选择常用方案").setItems(arrayOf(
            "只读中文字幕，免配置", "纯本地 · SenseVoice + 本机翻译服务",
            "混合 · 本地识别 + OpenCode Go", "云端 · 阿里云识别 + OpenCode Go"
        )) { _, i ->
            val (a,t) = choices[i]
            review.setSelection(ReviewMode.AUTO.ordinal)
            split.setSelection(if (i == 0) 0 else AnalysisMode.RULE.ordinal)
            tone.setSelection(0)
            asr.setSelection(a.ordinal)
            text.setSelection(t.ordinal)
            showService(t)
            refresh()
        }.show()
    }
    val polish = CheckBox(this).apply {
        this.text = "也为中文字幕补标点（Go 同时生成英文读音）"
        isChecked = old.polish
        minHeight = dp(48)
        group.addView(this)
    }
    text.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, index: Int, id: Long) {
            showService(TextService.values()[index])
            polish.visibility = if (index == TextService.OFF.ordinal) View.GONE else View.VISIBLE
        }
    }
    polish.visibility = if (old.service == TextService.OFF) View.GONE else View.VISIBLE
    section("什么时候开始配音？","边分析边播放能更早开播。等待全片可减少中途停顿。")
    val wait = select(listOf("边分析边播放","等待全片分析完成"),if (old.waitAll) 1 else 0)
    group = content
    label("启用云端后，打开视频会按需发送音频或字幕，可能计费。保存后重新打开视频生效。")
    val dialog = page.dialog
    content.addView(page.action("恢复默认设置").apply {
        setTextColor(android.graphics.Color.parseColor("#B3C0D4"))
        setOnClickListener {
            AlertDialog.Builder(this@dubbingSettings).setMessage("清除 AI 配音配置和全部 API 密钥？已下载的模型和脚本会保留。")
                .setNegativeButton("取消",null).setPositiveButton("清除") { _, _ -> save(DubbingOptions()); dialog.dismiss() }.show()
        }
    })
    page.end.apply {
        visibility = View.VISIBLE
        this.text = "保存"
    }
    page.end.setOnClickListener {
        val service = TextService.values()[text.selectedItemPosition]
        val endpoint = url.text.toString().trim()
        val saved = fields.mapValues { (_, controls) ->
            ServiceProfile(controls.second.text.toString().trim(),controls.third.text.toString().trim())
        }
        val active = saved[service] ?: ServiceProfile("","")
        val choice = DubbingOptions(Recognition.values()[asr.selectedItemPosition], service,
            active.model, endpoint, workspace.text.toString().trim(),
            service != TextService.OFF && polish.isChecked, wait.selectedItemPosition == 1,
            audioKey.text.toString().trim(), active.key, saved,
            AnalysisMode.values()[split.selectedItemPosition],
            if (tone.selectedItemPosition == 1) AnalysisMode.GO else AnalysisMode.OFF,
            sentenceField.text.toString().trim(), toneField.text.toString().trim(),promptDraft.toMap(),
            ReviewMode.values()[review.selectedItemPosition],reviewField.text.toString().trim())
        fun missing(field: EditText, message: String) {
            field.requestFocus()
            field.error = message
        }
        when {
            choice.reviewEnabled && choice.goProfile.key.isBlank() -> missing(go.third,"识别纠错需要 OpenCode Go 密钥")
            choice.reviewEnabled && choice.reviewId.isBlank() -> missing(reviewField,"请选择纠错模型或 Go 默认模型")
            (choice.split == AnalysisMode.GO || choice.tone == AnalysisMode.GO) && choice.goProfile.key.isBlank() ->
                missing(go.third,"断句或语气分析需要 OpenCode Go 密钥")
            choice.split == AnalysisMode.GO && choice.sentenceId.isBlank() -> missing(sentenceField,"请选择断句模型或 Go 默认模型")
            choice.tone == AnalysisMode.GO && choice.toneId.isBlank() -> missing(toneField,"请选择语气模型或 Go 默认模型")
            service != TextService.OFF && active.model.isBlank() -> missing(fields.getValue(service).second,"请填写模型 ID")
            service in listOf(TextService.GO,TextService.CUSTOM) && active.key.isBlank() ->
                missing(fields.getValue(service).third,"请填写 API Key")
            service == TextService.CUSTOM && runCatching { choice.textUrl() }.isFailure -> missing(url,"请输入完整 HTTPS 地址")
            choice.recognition == Recognition.CLOUD && !choice.workspace.matches(Regex("[a-zA-Z0-9-]{1,63}")) ->
                missing(workspace,"请填写北京工作空间 ID")
            choice.recognition == Recognition.CLOUD && choice.audioKey.isBlank() -> missing(audioKey,"请填写阿里云 API Key")
            else -> { save(choice); dialog.dismiss() }
        }
    }
    downloads.addListener(refresh)
    dialog.setOnDismissListener { downloads.removeListener(refresh) }
    page.show()
}

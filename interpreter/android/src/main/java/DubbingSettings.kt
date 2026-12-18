package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.*

enum class Recognition(val label: String) {
    OFF("关闭 · 只用字幕"), SENSE("本机 SenseVoice"), WHISPER("本机 Whisper Tiny"), CLOUD("阿里云 Qwen3-ASR-Flash")
}
enum class TextService(val label: String) {
    OFF("关闭 · 仅中文音轨或中文字幕"), GO("OpenCode Go"), LOCAL("本机服务 · Qwen / MNN-Pocket"), CUSTOM("自定义 OpenAI 兼容服务")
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
    val profiles: Map<TextService,ServiceProfile> = emptyMap()
) {
    override fun toString() = "DubbingOptions($recognition, $service, <redacted>)"
    fun textUrl(): String = when (service) {
        TextService.GO -> "https://opencode.ai/inference/go/openai/v1/chat/completions"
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
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val p = (20 * resources.displayMetrics.density).toInt()
        setPadding(p, p/2, p, p)
    }
    fun label(value: String) = TextView(this).apply { text = value; content.addView(this) }
    fun select(items: List<String>, index: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@dubbingSettings, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(index)
        content.addView(this)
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
        content.addView(this)
    }
    label("快速选择 · 仍可单独调整各项，保存后生效")
    val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; content.addView(this) }
    label("优先中文字幕，其次外语字幕。确认无字幕时才识别音轨。")
    val asr = select(Recognition.values().map { it.label }, old.recognition.ordinal)
    val workspace = field("阿里云北京 Workspace ID", old.workspace)
    val audioKey = field("阿里云 API Key", old.audioKey, true)
    label("所有识别方式需 Silero 检测人声。本机识别另需对应模型。")
    val downloads = SpeakerModelDownloads.get(this)
    val store = SpeakerModelStore(this)
    val updates = AsrModels.all.map { model ->
        val button = Button(this)
        content.addView(button)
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
            val s = downloads.state(model)
            val action = when {
                s.downloading -> "取消 · ${s.done * 100 / model.bytes}%"
                store.installedDir(model) != null -> "已安装 · 删除"
                else -> "下载 ${(model.bytes + 999999)/1000000} MB " + s.notice.orEmpty()
            }
            button.text = "${model.title} · $action"
        }
        ::refresh
    }
    val refresh: () -> Unit = { updates.forEach { it() } }
    refresh()
    label("外语翻译 · 本机服务需自行启动在 127.0.0.1:8080")
    val text = select(TextService.values().map { it.label }, old.service.ordinal)
    val profiles = old.profiles + (old.service to ServiceProfile(old.model,old.textKey))
    val fields = listOf(TextService.GO,TextService.LOCAL,TextService.CUSTOM).associateWith { service ->
        val title = label(service.label)
        val model = field("模型 ID", profiles[service]?.model.orEmpty())
        val key = field("API Key", profiles[service]?.key.orEmpty(),true)
        Triple(title,model,key)
    }
    val url = field("自定义 HTTPS 完整对话地址", old.endpoint)
    url.addTextChangedListener(object: android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            fields.getValue(TextService.CUSTOM).third.text.clear()
        }
        override fun afterTextChanged(s: android.text.Editable?) {}
    })
    fun showService(service: TextService) {
        for ((type, controls) in fields) {
            val visibility = if (service == type) android.view.View.VISIBLE else android.view.View.GONE
            controls.first.visibility = visibility
            controls.second.visibility = visibility
            controls.third.visibility = if (type == TextService.LOCAL) android.view.View.GONE else visibility
        }
        url.visibility = if (service == TextService.CUSTOM) android.view.View.VISIBLE else android.view.View.GONE
    }
    showService(old.service)
    text.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, index: Int, id: Long) {
            showService(TextService.values()[index])
        }
    }
    fun preset(title: String, recognition: Recognition, service: TextService) {
        val button = Button(this).apply {
            this.text = title
            setOnClickListener {
                asr.setSelection(recognition.ordinal)
                text.setSelection(service.ordinal)
                showService(service)
            }
        }
        presets.addView(button,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
    }
    preset("纯本地", Recognition.SENSE, TextService.LOCAL)
    preset("混合", Recognition.SENSE, TextService.GO)
    preset("云端优先", Recognition.CLOUD, TextService.GO)
    val polish = CheckBox(this).apply { this.text = "同时为中文字幕补标点"; isChecked = old.polish; content.addView(this) }
    val wait = CheckBox(this).apply { this.text = "等待全片脚本完成后再配音"; isChecked = old.waitAll; content.addView(this) }
    label("云端默认关闭。启用后，分享或载入视频会按设置自动发送人声音频或字幕，可能计费。配置与密钥加密保存在本机，恢复默认会清除所有服务密钥。保存后重新载入视频生效。")
    val dialog = AlertDialog.Builder(this).setTitle("AI 配音")
        .setView(ScrollView(this).apply { addView(content) })
        .setNegativeButton("取消", null)
        .setNeutralButton("恢复默认") { _, _ ->
            AlertDialog.Builder(this).setMessage("清除 AI 配音配置和全部 API 密钥？已下载的模型和脚本会保留。")
                .setNegativeButton("取消",null).setPositiveButton("清除") { _, _ -> save(DubbingOptions()) }.show()
        }
        .setPositiveButton("保存") { _, _ ->
            val service = TextService.values()[text.selectedItemPosition]
            val endpoint = url.text.toString().trim()
            val saved = fields.mapValues { (_, controls) ->
                ServiceProfile(controls.second.text.toString().trim(),controls.third.text.toString().trim())
            }
            val active = saved[service] ?: ServiceProfile("","")
            save(DubbingOptions(Recognition.values()[asr.selectedItemPosition], service,
                active.model, endpoint, workspace.text.toString().trim(),
                polish.isChecked, wait.isChecked, audioKey.text.toString().trim(), active.key, saved))
        }.create()
    downloads.addListener(refresh)
    dialog.setOnDismissListener { downloads.removeListener(refresh) }
    dialog.show()
}

package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

fun Activity.serviceSettings(store: DubbingPreferences, changed: () -> Unit) {
    val page = PlayerPage(this,"服务配置")
    fun render() {
        val directory = store.directory()
        val routes = store.read().routes
        val active = savedVoice().engine
        val root = page.content
        root.removeAllViews()
        fun heading(text: String) {
            root.addView(page.text(text,16f,"#F5F8FF").apply {
                setTypeface(null,Typeface.BOLD)
                setPadding(0,page.dp(22),0,page.dp(8))
            })
        }
        fun open(kind: ServiceKind, existing: ServiceConfig?) {
            editService(store,kind,existing) { changed(); render() }
        }
        fun add(text: String, kinds: List<ServiceKind>) = page.action(text).apply {
            setBackgroundResource(R.drawable.button)
            root.addView(this,MATCH_PARENT,WRAP_CONTENT)
            setOnClickListener {
                AlertDialog.Builder(this@serviceSettings).setTitle("添加服务配置")
                    .setItems(kinds.map { "${it.title}　·　${it.abilities}" }.toTypedArray()) { _,i ->
                        open(kinds[i],null)
                    }.setNegativeButton("取消",null).show()
            }
        }
        fun row(c: ServiceConfig) {
            val selected = routes.references(c.id) || (c.engine != null && active == c.engine)
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.panel)
                setPadding(page.dp(16),page.dp(14),page.dp(16),page.dp(14))
                setOnClickListener { open(c.kind,c) }
            }
            val first = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            first.addView(page.text(c.name,16f,"#F5F8FF").apply { setTypeface(null,Typeface.BOLD) },
                LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            val info = when {
                c.problem() != null -> "待补全"
                selected -> "已选用"
                else -> "已保存"
            }
            first.addView(page.text("$info   ›",13f,if (selected) "#6DE3C5" else "#AEBED2"))
            box.addView(first)
            val detail = if (c.kind.text != null) c.model else
                c.kind.tts?.model.orEmpty() + if (c.canRecognize) " · ASR" else ""
            box.addView(page.text("${c.kind.title}   /   $detail",13f).apply { setPadding(0,page.dp(5),0,0) })
            root.addView(box,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { bottomMargin = page.dp(8) })
        }
        root.addView(page.text("一个平台可保存多份配置。这里只管理连接，任务和音色分别在首页选择。",14f))
        heading("文本模型")
        directory.entries.filter { it.kind.text != null }.forEach(::row)
        add("＋  添加文本服务",ServiceKind.entries.filter { it.text != null })
        heading("语音服务")
        directory.entries.filter { it.kind.tts != null }.forEach(::row)
        add("＋  添加语音服务",ServiceKind.entries.filter { it.tts != null })
        root.addView(page.text("在「音色与试听」选用云端配音。语音识别可使用北京地域的百炼配置。",13f)
            .apply { setPadding(0,page.dp(12),0,0) })
    }
    render()
    page.show()
}

private fun Activity.editService(
    store: DubbingPreferences, kind: ServiceKind, old: ServiceConfig?, saved: () -> Unit
) {
    val page = PlayerPage(this,if (old == null) "添加配置" else "编辑配置")
    val root = page.content
    val directory = store.directory()
    fun toast(value: String) = Toast.makeText(this,value,Toast.LENGTH_LONG).show()
    fun note(title: String) {
        root.addView(page.text(title,13f).apply { setPadding(0,page.dp(16),0,page.dp(4)) })
    }
    fun field(title: String, initial: String, secret: Boolean = false): EditText {
        note(title)
        val box = EditText(this).apply {
            setSingleLine()
            if (secret) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                isSaveEnabled = false
            }
            hint = title
            setText(initial)
        }
        root.addView(box,MATCH_PARENT,WRAP_CONTENT)
        return box
    }
    root.addView(page.text(kind.title,21f,"#F5F8FF").apply { setTypeface(null,Typeface.BOLD) })
    val note = when (kind) {
        ServiceKind.GO -> "用于翻译、断句、语气、纠错和说话人分析。每份配置可使用独立密钥和默认文本模型。"
        ServiceKind.CUSTOM -> "兼容 OpenAI 的文本对话接口。更换地址后请重新输入密钥。"
        ServiceKind.LOCAL -> "需先在手机启动兼容服务，地址为 127.0.0.1:8080。"
        ServiceKind.TENCENT -> "使用 TokenHub 的 API Key，请在平台开通天籁语音合成。"
        ServiceKind.ALIYUN -> "用于 Qwen3-TTS。北京地域填写业务空间 ID 后，也可用于 Qwen3-ASR 识别。"
        else -> "语音合成 · " + kind.tts?.model.orEmpty()
    }
    root.addView(page.text(note,14f).apply { setPadding(0,page.dp(8),0,page.dp(8)) })
    var defaultName = kind.title
    var seq = 2
    while (directory.entries.any { it.name == defaultName }) defaultName = "${kind.title} ${seq++}"
    val initial = old ?: ServiceConfig(name=defaultName,kind=kind)
    val name = field("配置名称",initial.name)
    val url = if (kind == ServiceKind.CUSTOM) field("完整 HTTPS 对话地址",initial.endpoint) else null
    val key = if (kind != ServiceKind.LOCAL) field("API Key",initial.key,true) else null
    url?.addTextChangedListener(object: android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {}
        override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) { key?.text?.clear() }
        override fun afterTextChanged(s: android.text.Editable?) {}
    })
    val model = if (kind.text != null) field("默认文本模型 ID",initial.model) else null
    val region = if (kind == ServiceKind.ALIYUN) {
        note("API Key 所属地域")
        Spinner(this).apply {
            adapter = ArrayAdapter(this@editService,android.R.layout.simple_spinner_dropdown_item,listOf("北京","新加坡"))
            setSelection(if (initial.singapore) 1 else 0)
            root.addView(this,MATCH_PARENT,page.dp(52))
        }
    } else null
    val workspace = if (kind == ServiceKind.ALIYUN) field("业务空间 ID · 仅合成时可留空",initial.workspace) else null
    val selectedEffort = if (kind == ServiceKind.GO && model != null) {
        val picker = GoPicker(page)
        picker.button(root,model)
        val read = picker.effort(root,model,initial.effort)
        root.addView(page.text("合并请求共用此档位。任务改用其他模型时使用服务默认强度。",13f))
        read
    } else null
    fun draft() = initial.copy(
        effort = selectedEffort?.invoke().orEmpty(),
        name = name.text.toString().trim(), key = key?.text?.toString()?.trim().orEmpty(),
        model = model?.text?.toString()?.trim().orEmpty(), endpoint = url?.text?.toString()?.trim().orEmpty(),
        workspace = workspace?.text?.toString()?.trim().orEmpty(), singapore = region?.selectedItemPosition == 1
    )
    if (kind == ServiceKind.GO && model != null) {
        root.addView(page.action("测试默认模型 · 调用 1 次").apply {
            setOnClickListener {
                val c = draft()
                c.problem()?.let { return@setOnClickListener toast(it) }
                isEnabled = false
                text = "正在测试…"
                Thread {
                    val result = runCatching {
                        DubbingApi(DubbingOptions(service=TextService.GO,model=c.model,textKey=c.key,goEffort=c.effort)) {
                            isDestroyed
                        }.checkGo(c.model)
                    }
                    runOnUiThread {
                        if (!page.dialog.isShowing || isDestroyed) return@runOnUiThread
                        isEnabled = true
                        text = "测试默认模型 · 调用 1 次"
                        val error = result.exceptionOrNull()
                        toast(when (error) {
                            null -> "已连接 · ${c.model}"
                            is IllegalStateException -> error.message ?: "模型不可用"
                            else -> "连接失败，请检查网络或模型 ID"
                        })
                    }
                }.start()
            }
        })
    }
    if (old != null) {
        root.addView(page.action("删除这份配置").apply {
            setTextColor(Color.parseColor("#FF9E98"))
            setOnClickListener {
                if (store.read().routes.references(old.id) || old.engine != null && savedVoice().engine == old.engine)
                    return@setOnClickListener toast("这份配置已选用，请先更换任务配置或默认音色")
                AlertDialog.Builder(this@editService).setTitle("删除「${old.name}」？")
                    .setMessage("密钥会一并移除。使用此配置的角色将恢复自动选音。")
                    .setPositiveButton("删除") { _,_ ->
                        store.saveDirectory(ServiceDirectory(directory.entries.filterNot { it.id == old.id }))
                        saved()
                        page.dialog.dismiss()
                    }.setNegativeButton("取消",null).show()
            }
        })
    }
    page.end.visibility = View.VISIBLE
    page.end.text = "保存"
    page.end.setOnClickListener {
        val config = draft()
        config.problem()?.let { return@setOnClickListener toast(it) }
        if (store.read().routes.recognition == config.id && !config.canRecognize)
            return@setOnClickListener toast("语音识别正在使用这份配置，需选择北京并填写业务空间 ID")
        val next = runCatching { directory.with(config) }.getOrElse {
            return@setOnClickListener toast("请换一个不重复的配置名称")
        }
        store.saveDirectory(next)
        saved()
        page.dialog.dismiss()
        toast("已保存「${config.name}」")
    }
    page.show()
}

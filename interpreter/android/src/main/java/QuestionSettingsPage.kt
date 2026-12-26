package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

internal fun Activity.questionSettings(prefs: QuestionPreferences, manage: () -> Unit, changed: () -> Unit) {
    val page = PlayerPage(this,"问答与听书设置")
    val root = page.content
    val directory = prefs.directory()
    var draft = prefs.read(directory)
    val models = SpeakerModelStore(this)
    val downloads = SpeakerModelDownloads.get(this)
    val picker = GoPicker(page)
    fun section(text: String) {
        root.addView(page.text(text,17f,UiColors.ink).apply {
            setTypeface(null,Typeface.BOLD)
            setPadding(0,page.dp(20),0,page.dp(6))
        })
    }
    fun note(text: String) {
        root.addView(page.text(text,13f).apply { setPadding(0,page.dp(4),0,page.dp(8)) })
    }
    fun action(title: String) = page.action(title).also { root.addView(it,MATCH_PARENT,WRAP_CONTENT) }
    fun toast(message: String) = Toast.makeText(this,message,Toast.LENGTH_SHORT).show()
    note("视频问答和听书共用。模型或推理强度的改动从下次提问或写作开始生效。")
    section("回答问题")
    val service = action("")
    val modelGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    root.addView(modelGroup,MATCH_PARENT,WRAP_CONTENT)
    var selection: () -> QuestionSettings = { draft }
    fun showAccount() {
        val account = directory.texts.find { it.id == draft.serviceId }
        modelGroup.removeAllViews()
        service.text = if (account != null) "${account.name}   ›" else "选择已配置的文本服务   ›"
        service.visibility = if (directory.texts.isEmpty()) View.GONE else View.VISIBLE
        selection = { draft }
        if (account == null) return
        val model = EditText(this).apply {
            hint = "问答模型 ID"
            setSingleLine()
            setText(draft.model.ifBlank { account.model })
            isSaveEnabled = false
        }
        modelGroup.addView(model,MATCH_PARENT,WRAP_CONTENT)
        val level: () -> String = if (account.kind == ServiceKind.GO) {
            picker.button(modelGroup,model)
            val read = picker.effort(modelGroup,model,draft.effort)
            modelGroup.addView(page.text("高或最高适合复杂问题，回答会稍慢。可用档位由所选模型提供。",13f))
            read
        } else ({ "" })
        selection = {
            val id = model.text.toString().trim().ifBlank { account.model }
            val info = picker.details(id)
            draft.copy(model=id,effort=level(),
                context=info?.context ?: if (id==draft.model) draft.context else 0,
                input=info?.input ?: if (id==draft.model) draft.input else 0)
        }
    }
    showAccount()
    service.setOnClickListener {
        val choices = directory.texts
        AlertDialog.Builder(this).setTitle("选择问答服务")
            .setItems(choices.map { "${it.name}\n${it.model}" }.toTypedArray()) { _,i ->
                val c = choices[i]
                if (c.id != draft.serviceId) {
                    draft = draft.copy(serviceId=c.id,model=c.model,context=0,input=0,
                        effort=if (c.kind == ServiceKind.GO && c.model == QUICK_FLASH) "high" else c.effort)
                    showAccount()
                }
            }.setNegativeButton("取消",null).show()
    }
    action("管理服务配置   ›").setOnClickListener {
        page.dialog.dismiss()
        manage()
    }
    section("没有字幕时")
    val mode = action("")
    fun showMode() {
        val title = when (draft.recognition) {
            Recognition.OFF -> "只读取视频字幕"
            Recognition.CLOUD -> directory.asr.find { it.id==draft.speechId }?.name ?: "请选择识别服务"
            else -> draft.recognition.label
        }
        mode.text = getString(R.string.question_mode,title)
    }
    mode.setOnClickListener {
        val choices = buildList {
            add(Triple("只读取视频字幕",Recognition.OFF,""))
            if (models.installedDir(AsrModels.sense) != null) add(Triple(Recognition.SENSE.label,Recognition.SENSE,""))
            if (models.installedDir(AsrModels.whisper) != null) add(Triple(Recognition.WHISPER.label,Recognition.WHISPER,""))
            directory.asr.forEach { add(Triple("云端 · ${it.name}",Recognition.CLOUD,it.id)) }
        }
        AlertDialog.Builder(this).setTitle("选择语音识别")
            .setItems(choices.map { it.first }.toTypedArray()) { _,i ->
                val (_,recognition,id) = choices[i]
                draft = draft.copy(recognition=recognition,speechId=id)
                showMode()
            }.setNegativeButton("取消",null).show()
    }
    showMode()
    note("有字幕时直接使用原文。识别原声需要 Silero VAD，离线识别还需要一款语音模型。下载完成后在上方选择。")
    val updates = AsrModels.all.map { m ->
        val button = action("")
        button.setOnClickListener {
            when {
                downloads.state(m).downloading -> downloads.cancel(m)
                downloads.isBusy() -> toast("已有模型正在下载")
                else -> downloads.start(m)
            }
        }
        fun update() {
            val state = downloads.state(m)
            val installed = models.installedDir(m) != null
            button.visibility = if (installed) View.GONE else View.VISIBLE
            button.text = if (state.downloading) "取消下载 ${m.title} · ${state.done*100/m.bytes}%"
                else "下载 ${m.title} · ${(m.bytes+999999)/1000000} MB  ${state.notice.orEmpty()}"
        }
        ::update
    }
    val refresh: () -> Unit = { updates.forEach { it() } }
    downloads.addListener(refresh)
    page.dialog.setOnDismissListener { downloads.removeListener(refresh) }
    note("提问时会把原文片段、问题和最近几轮对话发给所选文本服务。仅在选择云端识别时发送音频。")
    page.end.apply {
        text = "保存"
        visibility = View.VISIBLE
        setOnClickListener {
            val settings = selection()
            prefs.save(settings)
            page.dialog.dismiss()
            changed()
        }
    }
    page.show()
}

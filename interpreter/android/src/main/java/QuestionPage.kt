package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast

/** This view has no player, narration, translation or audio-focus controls. */
internal class QuestionPage(
    private val host: Activity, private val root: View, resources: ResourceScheduler,
    private val currentVideo: () -> Pair<String,Clip>?, private val manage: () -> Unit,
    private val pickHistory: ((String) -> Unit) -> Unit, loginChanged: () -> Unit
) {
    private fun view(id: Int) = root.findViewById<View>(id)
    private fun label(id: Int) = root.findViewById<TextView>(id)
    private fun button(id: Int) = root.findViewById<Button>(id)
    private fun on(id: Int, action: () -> Unit) = view(id).setOnClickListener { action() }
    private fun View.show(visible: Boolean) {
        visibility = if (visible) View.VISIBLE else View.GONE
    }
    private fun toast(text: String) = Toast.makeText(host,text,Toast.LENGTH_SHORT).show()
    private val ui = QuestionViews(host)
    private val flow = (host.application as InterpreterApplication).questions.also { it.budget = resources }
    private val observer: () -> Unit = {
        render(flow.state)
        if (visible && flow.state.link.isEmpty() && lastRevision != flow.revision) {
            lastRevision = flow.revision
            flow.recent(callback=::renderHistory)
        }
    }
    private var lastRevision = -1L
    private val link = root.findViewById<EditText>(R.id.question_link)
    private val draft = root.findViewById<EditText>(R.id.question_input)
    private val messages = root.findViewById<ListView>(R.id.question_messages)
    private val picker = ConversationPicker(host)
    private val sources = QuestionSources(host) { loginChanged(); refresh() }
    private val adapter = QuestionMessages(host) { q -> flow.state.clip?.let { sources.preview(it,q) } }
    private var visible = false
    private var resumed = false
    private var shownSession: String? = null
    private var scrollVersion = 0L
    private var target: Pair<String,Int>? = null
    private var previousTasks = emptyList<QuestionTaskRow>()
    private val timer = object : Runnable {
        override fun run() {
            root.removeCallbacks(this)
            val s = flow.state
            if (!visible || !resumed || !s.busy) return
            val elapsed = (SystemClock.elapsedRealtime()-s.started)/1000
            label(R.id.question_thinking).text = when {
                s.waiting -> "等待第一段文字，提取后自动发送"
                s.deep -> "正在深度思考 · $elapsed 秒"
                else -> "正在回答 · $elapsed 秒"
            }
            root.postDelayed(this,1000)
        }
    }

    init {
        flow.observe(observer)
        messages.isSaveEnabled = false
        messages.adapter = adapter
        bindVideoLink(link,view(R.id.question_clear_link),button(R.id.question_extract)) {
            button(R.id.question_extract).isEnabled = link.text.isNotBlank()
        }
        on(R.id.question_extract) { open(link.text.toString()) }
        on(R.id.question_setup) { setup() }
        root.findViewById<android.widget.Switch>(R.id.question_alerts).apply {
            isChecked = flow.settings.completionAlerts
            setOnCheckedChangeListener { _, enabled ->
                flow.settings.completionAlerts = enabled
                if (enabled) requestNotifications()
            }
        }
        on(R.id.question_count) { retention() }
        on(R.id.question_expand) {
            val id = flow.state.conversation.id
            val expanded = !flow.settings.expanded(id)
            flow.settings.expand(id,expanded)
            scopeButton(flow.state)
            toast(if (expanded) "允许补充视频外知识，会单独标注" else "只依据视频原文回答")
        }
        on(R.id.question_all) {
            flow.recent { records ->
                if (visible && flow.state.link.isBlank()) picker.show(records,open={ open(it.link,it.clip,it.id) },remove=::forget)
            }
        }
        on(R.id.question_new) { newChat() }
        on(R.id.question_switch) { chats() }
        on(R.id.question_login) { sources.login() }
        on(R.id.question_history) { pickHistory { open(it) } }
        on(R.id.question_use_clip) { currentVideo()?.let { open(it.first,it.second) } }
        on(R.id.question_change) { change() }
        on(R.id.question_menu) { menu() }
        on(R.id.question_retry) {
            when {
                flow.state.extracting -> flow.stopInput()
                flow.state.status.contains("登录") -> sources.login()
                flow.state.status.contains("设置") || flow.state.status.contains("请先下载") -> setup()
                else -> { flow.retryInput(refreshSubtitles=flow.state.text?.complete==true) }
            }
        }
        on(R.id.question_source) {
            val clip = flow.state.clip
            val text = flow.state.text
            if (clip != null && text != null) sources.original(clip,text)
        }
        on(R.id.question_send) { send(draft.text.toString()) }
        on(R.id.question_reask) {
            val s = flow.state
            if (s.busy) {
                flow.stopAnswer()
                if (draft.text.isBlank()) draft.setText(s.asking)
            } else {
                if (!s.ready && !s.extracting) flow.retryInput()
                send(s.asking)
            }
        }
        on(R.id.question_summary) { send("请总结视频的主要观点，按重要程度列出要点。") }
        on(R.id.question_chapters) { send("请按时间顺序梳理这一段视频讲了什么，列出关键转折和对应时间。") }
        on(R.id.question_examples) { send("视频举了哪些具体例子？分别说明了什么？") }
        draft.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = updateSend(flow.state)
        })
        draft.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) {
                send(draft.text.toString())
                true
            } else false
        }
    }

    fun show(value: Boolean) {
        visible = value
        root.show(value)
        if (value) refresh() else {
            hideKeyboard()
            root.removeCallbacks(timer)
        }
    }

    fun refresh() {
        if (!visible) return
        if (flow.state.link.isEmpty()) {
            flow.homeShown()
            lastRevision = flow.revision
            val current = currentVideo()
            label(R.id.question_use_clip).apply {
                show(current!=null)
                text = current?.let { "使用同传中的视频  ·  ${it.second.title}" }.orEmpty()
            }
            val cookie = CookieManager.getInstance().getCookie("https://www.bilibili.com")
            val logged = cookie?.split(';')?.any { it.trim().startsWith("SESSDATA=") &&
                it.substringAfter('=').isNotBlank() } == true
            label(R.id.question_login).text = if (logged) "已登录 B 站" else "登录 B 站"
            flow.recent(callback=::renderHistory)
        }
        val conf = flow.settings.options()
        val info = when {
            conf.account == null -> "提问前请在「问答设置」中选择文本服务"
            conf.service == TextService.GO -> "${conf.model}  ·  推理强度 ${effortNames[conf.effort] ?: "默认"}" +
                if (conf.model == QUICK_FLASH || conf.context.window >= 1_000_000) "\n${conf.context.label}" else ""
            else -> conf.model
        }
        label(R.id.question_service).text = info
        render(flow.state)
    }

    private fun renderHistory(records: List<QuestionRecord>) {
        if (!visible || flow.state.link.isNotEmpty()) return
        val list = root.findViewById<LinearLayout>(R.id.question_recent)
        list.removeAllViews()
        view(R.id.question_recent_title).show(true)
        button(R.id.question_count).text = if (flow.settings.recentLimit == 0) "不限条数 ▾" else "保留 ${flow.settings.recentLimit} 条 ▾"
        view(R.id.question_all).show(records.isNotEmpty())
        for (r in records) {
            val row = picker.row(r,true,false,{ open(r.link,r.clip,r.id) },{ forget(r) })
            list.addView(row,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { bottomMargin=ui.dp(8) })
        }
    }

    private fun retention() {
        val previous = flow.settings.recentLimit
        val labels = recentSizes.map(::recentLabel).toTypedArray()
        AlertDialog.Builder(host).setTitle("保留最近多少个问答视频")
            .setSingleChoiceItems(labels,recentSizes.indexOf(previous)) { dialog, index ->
                dialog.dismiss()
                val limit = recentSizes[index]
                if (previous != limit) {
                    fun applyLimit() {
                        flow.setLimit(limit)
                        refresh()
                    }
                    if (limit == 0 || previous > 0 && limit > previous) applyLimit()
                    else AlertDialog.Builder(host).setTitle("仅保留最近 $limit 个视频？")
                        .setMessage("更早视频的全部问答将从本机永久删除，排队中、运行中和有未读结果的视频会保留。查看后退出对话时再按上限清理。不会删除同传历史、字幕和音色。")
                        .setPositiveButton("确认并清理") { _, _ -> applyLimit() }
                        .setNegativeButton("取消",null).show()
                }
            }.setNegativeButton("取消",null).show()
    }

    private fun scopeButton(s: QuestionState) {
        val expanded = flow.settings.expanded(s.conversation.id)
        button(R.id.question_expand).apply {
            isEnabled = s.clip != null && !s.changingChat && !s.busy
            val label = if (expanded) "可扩展" else "仅视频"
            if (text == label) return@apply
            text = label
            contentDescription = if (expanded) "可扩展，点击改为仅视频" else "仅视频，点击允许模型扩展回答"
            background = ui.card(if (expanded) "#254940" else "#29374D",12)
            setTextColor(Color.parseColor(if (expanded) "#9CFFE5" else "#C4D8FA"))
        }
    }

    private fun forget(r: QuestionRecord) {
        picker.confirm("删除该视频的全部对话","《${r.clip.title}》的问答记录将被删除。同传历史、进度和原文缓存会保留。") {
            flow.forget(r.clip,::renderHistory)
        }
    }

    private fun newChat() {
        val s = flow.state
        if (s.conversation.turns.isEmpty() && s.conversation.name.isEmpty() && s.asking.isBlank()) {
            toast("当前已是空白对话")
            return
        }
        draft.text.clear()
        flow.changeChat(ChatAction.NEW)
    }

    private fun deleteChat(r: QuestionRecord) {
        picker.confirm("删除这条对话","“${r.title}”中的问答将被删除，其他对话和视频原文会保留。") {
            if (r.id==flow.state.conversation.id) draft.text.clear()
            flow.changeChat(ChatAction.DELETE,r.id)
        }
    }

    private fun chats() {
        val s = flow.state
        picker.show(s.records,s.conversation.id,{
            draft.text.clear()
            flow.changeChat(ChatAction.SWITCH,it.id)
        },::newChat,::deleteChat)
    }

    private fun requestNotifications() {
        if (android.os.Build.VERSION.SDK_INT < 33 || host.isFinishing) return
        val permission = android.Manifest.permission.POST_NOTIFICATIONS
        val prefs = host.getSharedPreferences("question-alerts",0)
        if (host.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
            prefs.getBoolean("prompted",false)) return
        prefs.edit().putBoolean("prompted",true).apply()
        host.requestPermissions(arrayOf(permission),250)
    }

    fun destination(session: String, turn: Int) {
        picker.dismiss()
        sources.close()
        if (session.isBlank()) { change(); return }
        flow.locate(session) { record ->
            if (record == null) toast("这条对话已经删除")
            else open(record.link,record.clip,session,turn)
        }
    }

    fun open(text: String, clip: Clip? = null, session: String? = null, turn: Int? = null) {
        if (text.isBlank()) return
        shownSession = null
        target = if (session != null && turn != null && turn > 0) session to turn else null
        hideKeyboard()
        picker.dismiss()
        sources.close()
        draft.text.clear()
        link.setText(text.trim())
        flow.open(text,clip,session,turn != null)
    }

    fun back(): Boolean {
        if (!visible || flow.state.link.isEmpty()) return false
        change()
        return true
    }

    private fun change() {
        target = null
        hideKeyboard()
        flow.leave()
        draft.text.clear()
        link.selectAll()
        refresh()
    }

    private fun menu() {
        val s = flow.state
        val chat = s.conversation
        val options = linkedMapOf<String,() -> Unit>("问答设置" to ::setup)
        options["通知设置"] = {
            host.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,host.packageName))
        }
        if (s.clip != null && !s.changingChat) {
            options["切换对话"] = ::chats
            options["重命名对话"] = { picker.rename(chat.name) { flow.changeChat(ChatAction.RENAME,chat.id,it) } }
            options["清空当前对话"] = {
                picker.confirm("清空当前对话","仅清空这条对话的内容。其他对话和视频原文会保留。") {
                    draft.text.clear()
                    flow.changeChat(ChatAction.CLEAR,chat.id)
                }
            }
            options["删除当前对话"] = { s.records.find { it.id==chat.id }?.let(::deleteChat) }
            if (!s.extracting) options["刷新视频字幕"] = { flow.retryInput(refreshSubtitles=true) }
        }
        AlertDialog.Builder(host).setTitle("视频问答").setItems(options.keys.toTypedArray()) { _,index ->
            options.values.elementAt(index)()
        }.show()
    }

    private fun setup() {
        val before = flow.settings.read()
        host.questionSettings(flow.settings,manage) {
            val now = flow.settings.read()
            val s = flow.state
            if (s.clip != null && (before.recognition!=now.recognition || before.speechId!=now.speechId ||
                s.status.contains("请先下载") || s.status.contains("设置")) && s.text?.complete!=true) {
                if (s.extracting) flow.stopInput()
                flow.retryInput()
            }
            refresh()
            toast("问答设置已保存")
        }
    }

    private fun send(value: String) {
        val question = value.trim()
        if (!flow.state.canAsk || question.isEmpty()) return
        val options = flow.settings.options()
        if (options.service == TextService.OFF) {
            draft.setText(question)
            toast("请先选择问答服务")
            setup()
            return
        }
        hideKeyboard()
        draft.text.clear()
        flow.ask(question,flow.settings.expanded(flow.state.conversation.id))
    }

    private fun updateSend(s: QuestionState) {
        button(R.id.question_send).isEnabled = s.canAsk && draft.text.isNotBlank()
        view(R.id.question_suggestions).show(s.canAsk && draft.text.isBlank() && s.conversation.turns.isEmpty() && s.asking.isEmpty())
    }

    private fun render(s: QuestionState) {
        if (!visible || host.isDestroyed) return
        view(R.id.question_home).show(s.link.isEmpty())
        view(R.id.question_chat).show(s.link.isNotEmpty())
        if (s.link.isEmpty()) {
            shownSession = null
            scrollVersion++
            renderTasks()
            adapter.submit(s)
            root.removeCallbacks(timer)
            return
        }
        scopeButton(s)
        label(R.id.question_title).text = s.clip?.title ?: if (s.extracting) "正在打开视频…" else "暂未打开视频"
        label(R.id.question_status).apply {
            text = s.sourceLine
            setTextColor(Color.parseColor(if (s.inputInterrupted) "#FFD598" else "#C3D3E7"))
        }
        button(R.id.question_source).show(s.ready)
        button(R.id.question_retry).apply {
            show(s.extracting || s.inputInterrupted || s.text?.complete != true)
            text = when {
                s.extracting -> "暂停"
                s.status.contains("登录") -> "登录"
                s.status.contains("设置") || s.status.contains("请先下载") -> "设置"
                s.status.startsWith("已暂停") || s.status.endsWith("已暂停") -> "继续"
                else -> "重试"
            }
        }
        view(R.id.question_chat_bar).show(s.clip != null)
        button(R.id.question_switch).apply {
            val current = s.conversation.name.ifBlank { "当前对话" }
            val description = if (s.changingChat) "正在切换…" else "对话 · ${s.records.size}   $current"
            if (text != description) text = description
            isEnabled = !s.changingChat
        }
        button(R.id.question_new).isEnabled = !s.changingChat
        val session = s.conversation.id
        val entering = shownSession != session
        val following = messages.lastVisiblePosition >= adapter.count-1
        val submitted = adapter.submit(s)
        if (resumed && s.clip != null) flow.seen(session)
        val jump = target?.takeIf { it.first == session }?.let {
            answerPosition(it.second,s.conversation.turns.size)
        }
        if (jump != null) target = null
        shownSession = session
        if (jump != null || entering || submitted && (following || s.busy)) {
            val index = jump ?: latestQuestionPosition(adapter.count)
            if (index != null) positionAfterLayout(session,index)
        }
        view(R.id.question_intro).show(adapter.count==0 && s.clip!=null && s.canAsk)
        messages.show(adapter.count>0)
        view(R.id.question_notice).show(s.asking.isNotEmpty() || s.error.isNotEmpty())
        button(R.id.question_reask).show(s.asking.isNotEmpty())
        label(R.id.question_reask).text = if (s.busy) "停止" else "重试"
        if (s.busy) timer.run() else {
            root.removeCallbacks(timer)
            label(R.id.question_thinking).text = s.error
        }
        updateSend(s)
    }

    // ListView can discard a selection made before it consumes notifyDataSetChanged.
    private fun positionAfterLayout(session: String, index: Int) {
        val version = ++scrollVersion
        messages.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                messages.viewTreeObserver.removeOnPreDrawListener(this)
                if (scrollVersion != version || flow.state.conversation.id != session ||
                    index !in 0 until adapter.count || !messages.isShown) return true
                messages.setSelectionFromTop(index,0)
                return false
            }
        })
        messages.requestLayout()
    }

    private fun renderTasks() {
        val tasks = flow.tasks()
        if (tasks == previousTasks) return
        val list = root.findViewById<LinearLayout>(R.id.question_tasks)
        if (tasks.map { it.link } != previousTasks.map { it.link }) flow.recent(callback=::renderHistory)
        previousTasks = tasks
        list.removeAllViews()
        list.show(tasks.isNotEmpty())
        if (tasks.isEmpty()) return
        list.addView(ui.label("后台任务 · ${tasks.size}",16,"#8DECD8"))
        for (task in tasks) {
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = ui.card("#1B2D38")
                setPadding(ui.dp(14),ui.dp(8),ui.dp(6),ui.dp(8))
                addView(LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(ui.label(task.title,15).apply { maxLines=1; ellipsize=android.text.TextUtils.TruncateAt.END })
                    addView(ui.label(task.detail,13,"#8DECD8").apply { maxLines=2; ellipsize=android.text.TextUtils.TruncateAt.END })
                },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
                addView(ui.label("取消",14,"#FFBDAD").apply {
                    gravity = android.view.Gravity.CENTER
                    contentDescription = "取消" + (if (task.session == null) "提取" else "回答") + " · " + task.title
                    setOnClickListener { flow.cancelTask(task) }
                },LinearLayout.LayoutParams(ui.dp(60),ui.dp(48)))
                setOnClickListener { open(task.link,task.clip,task.session) }
            }
            list.addView(row,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin=ui.dp(8) })
        }
    }

    private fun hideKeyboard() {
        host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken,0)
        root.requestFocus()
    }
    fun resume() { resumed=true; if (visible) refresh() }
    fun pause() { resumed=false; root.removeCallbacks(timer); sources.pause() }
    fun trim() = flow.trim()
    fun close() { pause(); picker.dismiss(); sources.close(); flow.detach(observer) }
}

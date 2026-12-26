package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*

internal class BookPage(private val host: Activity, private val root: View, private val budget: ResourceScheduler,
                        library: VideoLibrary, private val manage: ()->Unit, private val silenceVideo: ()->Unit) {
    private val flow=(host.application as InterpreterApplication).books
    private val reader=flow.reader
    private val ui=QuestionViews(host)
    private fun view(id:Int)=root.findViewById<View>(id)
    private fun label(id:Int)=root.findViewById<TextView>(id)
    private fun View.show(value:Boolean) { visibility=if (value) View.VISIBLE else View.GONE }
    private val link=root.findViewById<EditText>(R.id.book_link)
    private val modes=root.findViewById<RadioGroup>(R.id.book_modes)
    private val shelf=root.findViewById<LinearLayout>(R.id.book_list)
    private val prefs=flow.prefs
    private val style get()=BookStyle.entries.getOrNull(prefs.getInt("style",1)) ?: BookStyle.DEEP
    private val guide get()=prefs.getString("guide",BOOK_GUIDE) ?: BOOK_GUIDE
    private var lastVoice:VoiceChoice?=null
    private var picker:VoicePicker?=null
    private var detail:PlayerPage?=null
    private var progress: ArticleProgress? = null
    private var creating: Boolean? = null
    private fun editor(show: Boolean) {
        view(R.id.book_editor).show(show)
        label(R.id.book_create).text = if (show) "收起" else "＋ 新建"
        if (!show && link.hasFocus()) {
            link.clearFocus()
            host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken,0)
        }
    }
    private var rows:List<Article>?=null
    private val buttons=mutableMapOf<String,Button>()
    private val listener:()->Unit={ render() }
    private val activeInput get()=link.text.toString().trim()==flow.link
    private fun toast(msg:String)=Toast.makeText(host,msg,Toast.LENGTH_SHORT).show()

    init {
        library.bind(root,"听书") { receive(it,"") }
        view(R.id.book_create).setOnClickListener {
            creating = view(R.id.book_editor).visibility != View.VISIBLE
            editor(creating == true)
        }
        link.setText(flow.link)
        modes.check(if (prefs.getBoolean("separate",true)) R.id.book_separate else R.id.book_combined)
        modes.setOnCheckedChangeListener { _,id ->
            prefs.edit().putBoolean("separate",id==R.id.book_separate).apply()
            configure()
        }
        link.addTextChangedListener(object: TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
            override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {}
            override fun afterTextChanged(s:Editable?) { configure() }
        })
        link.setOnEditorActionListener { _,action,_ ->
            if (action==EditorInfo.IME_ACTION_GO) { view(R.id.book_resolve).performClick(); true } else false
        }
        view(R.id.book_resolve).setOnClickListener { receive(link.text.toString(),"") }
        view(R.id.book_setup).setOnClickListener { host.questionSettings(flow.settings,manage) { render() } }
        view(R.id.book_prompt).setOnClickListener {
            edit("写作提示词",guide,BOOK_GUIDE) { prefs.edit().putString("guide",it).apply() }
        }
        view(R.id.book_style).setOnClickListener {
            AlertDialog.Builder(host).setTitle("文章详略").setSingleChoiceItems(
                BookStyle.entries.map { it.label+" · "+it.guide }.toTypedArray(),style.ordinal
            ) { d,i -> prefs.edit().putInt("style",i).apply(); configure(); d.dismiss() }.show()
        }
        view(R.id.book_scope).setOnClickListener {
            val collection = flow.collection ?: return@setOnClickListener
            if (flow.source === collection) flow.useCollection(false)
            else AlertDialog.Builder(host).setTitle(collection.title)
                .setMessage("共 ${collection.parts.size} 集，时长 ${mediaTime(collection.parts.sumOf { it.clip.durationMs })}。生成时会处理整个合集，可能产生较多识别和模型费用。")
                .setPositiveButton("选整个合集") { _,_ -> if (flow.collection === collection) flow.useCollection(true) }
                .setNegativeButton("取消",null).show()
        }
        view(R.id.book_write).setOnClickListener {
            if (flow.settings.options().account==null) {
                toast("请先选择文本服务，听书与问答共用模型设置")
                view(R.id.book_setup).performClick()
            } else flow.start(modes.checkedRadioButtonId==R.id.book_separate && flow.source!!.parts.size>1,style,guide,budget)
        }
        view(R.id.book_cancel).setOnClickListener { flow.cancel() }
        root.findViewById<Switch>(R.id.book_autoplay).apply {
            isChecked=prefs.getBoolean("autoplay",true)
            setOnCheckedChangeListener { _,on -> prefs.edit().putBoolean("autoplay",on).apply() }
        }
        view(R.id.book_voice).setOnClickListener { voices() }
    }

    fun receive(input:String, emphasis:String) {
        if (input.isBlank()) return
        if (flow.running) { toast("有文章正在处理，请等待或先取消"); return }
        creating=true
        editor(true)
        link.setText(input.trim())
        link.clearFocus()
        host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken,0)
        (root as ScrollView).scrollTo(0,0)
        flow.prepare(input,emphasis,budget)
    }

    private fun configure() {
        val ready=activeInput && flow.source!=null
        view(R.id.book_config).show(ready)
        view(R.id.book_resolve).isEnabled=!flow.running && link.text.isNotBlank()
        link.isEnabled=!flow.running
        view(R.id.book_cancel).show(flow.running)
        view(R.id.book_write).isEnabled=!flow.running
        view(R.id.book_style).isEnabled=!flow.running
        view(R.id.book_prompt).isEnabled=!flow.running
        for (i in 0 until modes.childCount) modes.getChildAt(i).isEnabled=!flow.running
        val source=flow.source ?: return
        val n=source.parts.size
        val series = source.season>0
        val unit = if (series) "集" else "P"
        label(R.id.book_scope).apply {
            show(flow.collection != null)
            isEnabled = !flow.running
            text = if (series) "切回当前视频" else "选择整个合集 · ${flow.collection?.parts?.size} 集"
        }
        label(R.id.book_separate).text = if (series) "每集一篇" else host.getString(R.string.book_separate)
        label(R.id.book_title).text=source.title
        modes.show(n>1)
        val separate=n>1 && modes.checkedRadioButtonId==R.id.book_separate
        label(R.id.book_description).text=when {
            separate -> "共 $n $unit · 每${unit}一篇，带入前文要点和上篇结尾"
            n>1 -> "共 $n $unit · 合并去重，生成一篇完整文章"
            else -> "根据完整视频生成一篇文章"
        }+if (flow.focus.isNotEmpty()) "\n参考所选回答，重点以视频原文为准" else ""
        label(R.id.book_style).text=host.getString(R.string.book_length,style.label)
        label(R.id.book_write).text=if (flow.running) "生成中…" else if (separate) host.getString(R.string.book_generate_count,n) else host.getString(R.string.book_write)
    }

    private fun voices() {
        reader.pause()
        silenceVideo()
        picker=VoicePicker(host,reader.choice(),false,{}, { choice,speech ->
            speech.close()
            reader.choose(choice)
        },{ pack,id -> reader.choose(VoiceChoice(localEngine(pack.id),id.toString())) },
            reader::choose,book=true) { picker=null }
        picker?.show()
    }

    private fun edit(title:String, text:String, default:String?=null, save:(String)->Unit) {
        val field=EditText(host).apply { setText(text); textSize=16f; minLines=5; maxLines=14; gravity=Gravity.TOP }
        val dialog=AlertDialog.Builder(host).setTitle(title).setView(field)
            .setNegativeButton("取消",null).setPositiveButton("保存",null)
        if (default!=null) dialog.setNeutralButton("恢复默认",null)
        val shown=dialog.show()
        shown.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { field.setText(default) }
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value=field.text.toString().trim()
            if (value.isBlank()) { field.error="内容不能为空"; return@setOnClickListener }
            if (default!=null && value.length>2000) { field.error="提示词请控制在 2000 字以内"; return@setOnClickListener }
            save(value)
            shown.dismiss()
        }
    }

    private fun play(item:Article) {
        if (reader.active==item.id) reader.pause()
        else {
            silenceVideo()
            reader.play(item,flow::following)
        }
    }
    private fun playText(item:Article) = when {
        reader.active==item.id -> "暂停"
        reader.hasProgress(item.id) -> "继续"
        else -> "朗读"
    }
    private fun showArticle(item:Article) {
        val page=PlayerPage(host,"文章")
        detail=page
        page.dialog.setOnDismissListener { progress?.close(); progress=null; detail=null }
        page.content.addView(page.text(item.title,22f,UiColors.ink).apply {
            setTypeface(null,android.graphics.Typeface.BOLD)
        })
        val tools=LinearLayout(host).apply { orientation=LinearLayout.VERTICAL; visibility=View.GONE }
        page.end.apply {
            show(true)
            text="更多"
            setOnClickListener {
                tools.show(tools.visibility!=View.VISIBLE)
                text = if (tools.visibility==View.VISIBLE) "收起" else "更多"
                if (tools.visibility==View.VISIBLE) page.scrollToTop()
            }
        }
        page.content.addView(tools)
        tools.addView(LinearLayout(host).apply {
            addView(page.action("复制").apply { setOnClickListener {
                host.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(item.title,item.body))
            } })
            addView(page.action("编辑").apply { setOnClickListener {
                edit("编辑文章",item.body) { flow.edit(item,it); page.dialog.dismiss() }
            } })
            addView(page.action("从头听").apply { setOnClickListener { reader.reset(item.id); play(item) } })
            addView(page.action("删除").apply {
                setTextColor(UiColors.error)
                setOnClickListener {
                    AlertDialog.Builder(host).setTitle("删除这篇文章？").setMessage("原视频、问答和其他文章都会保留。")
                        .setNegativeButton("取消",null).setPositiveButton("删除") { _,_ ->
                            flow.delete(item)
                            page.dialog.dismiss()
                        }.show()
                }
            })
        })
        tools.addView(page.action("从原视频重新生成").apply {
            setOnClickListener {
                if (flow.running) toast("请等待当前写作任务结束")
                else { page.dialog.dismiss(); receive(item.source,"") }
            }
        })
        page.content.addView(page.text("点击正文定位 · 拖动进度条选段",13f).apply {
            setPadding(0,ui.dp(10),0,ui.dp(16))
        })
        progress=ArticleProgress(page,reader,item) { play(item) }
        page.show()
    }

    fun render() {
        if (root.visibility!=View.VISIBLE) return
        editor(creating ?: (flow.articles.isEmpty() || flow.running))
        configure()
        if (lastVoice==reader.choice()) return renderShelf()
        val choice=reader.choice()
        lastVoice=choice
        val id=localPackId(choice.engine) ?: choice.engine.orEmpty()
        val name=if (id.isBlank() || localPackId(choice.engine)==null && CloudProvider.from(id)==null)
            choice.name ?: "系统中文语音" else RoleVoice(id,choice.name?.toIntOrNull() ?: 0).playbackLabel(host.servicesOrEmpty())
        label(R.id.book_voice).text=host.getString(R.string.book_voice_label,name)
        renderShelf()
    }

    private fun renderShelf() {
        progress?.update()
        val recent=flow.articles.firstOrNull { it.id==reader.lastId }
            ?: flow.articles.firstOrNull { reader.hasProgress(it.id) }
        view(R.id.book_resume).show(recent!=null)
        if (recent!=null) {
            label(R.id.resume_title).text=recent.title
            label(R.id.resume_label).text=when {
                reader.active==recent.id -> reader.message
                reader.hasProgress(recent.id) -> "上次听到 · 第 ${reader.offset(recent.id)+1} 段"
                else -> "最近收听"
            }
            label(R.id.resume_read).apply { text=playText(recent); setOnClickListener { play(recent) } }
            view(R.id.resume_detail).setOnClickListener { showArticle(recent) }
            view(R.id.resume_title).setOnClickListener { showArticle(recent) }
        }
        label(R.id.book_status).apply {
            text=listOf(flow.status,reader.message.takeUnless { reader.active!=null && recent!=null }.orEmpty())
                .filter { it.isNotBlank() }.joinToString("\n")
            show(text.isNotEmpty())
        }
        if (rows !== flow.articles) {
            rows=flow.articles
            shelf.removeAllViews()
            buttons.clear()
            if (flow.articles.isEmpty()) shelf.addView(ui.label("文章生成后会保存在这里，点标题可阅读、选段和续听。",14,UiColors.muted))
            for (item in flow.articles) {
                val row=LinearLayout(host).apply {
                    gravity=Gravity.CENTER_VERTICAL
                    background=ui.card(UiColors.panel)
                    setPadding(ui.dp(14),ui.dp(12),ui.dp(4),ui.dp(12))
                    setOnClickListener { showArticle(item) }
                }
                row.addView(LinearLayout(host).apply {
                    orientation=LinearLayout.VERTICAL
                    addView(ui.label(item.title,16).apply { maxLines=2; ellipsize=android.text.TextUtils.TruncateAt.END })
                    addView(ui.label("${item.body.length} 字 · 约 ${maxOf(1,item.body.length/250)} 分钟",13,UiColors.muted))
                },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
                val button=Button(host,null,0,R.style.Action_Link).apply {
                    setTextColor(UiColors.accent); setOnClickListener { play(item) }
                }
                buttons[item.id]=button
                row.addView(button,ui.dp(68),ui.dp(48))
                shelf.addView(row,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin=ui.dp(9) })
            }
        }
        for (item in flow.articles) {
            buttons[item.id]?.text=playText(item)
        }
    }

    fun show(on:Boolean) {
        root.show(on)
        if (on) { lastVoice=null; flow.listener=listener; render() }
        else if (flow.listener===listener) flow.listener=null
    }
    fun close() { show(false); picker?.dismiss(); detail?.dialog?.dismiss() }
}

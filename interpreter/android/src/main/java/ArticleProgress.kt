package app.interpreter.bili

import android.graphics.Rect
import android.text.Spannable
import android.text.SpannableString
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.widget.*

internal class ArticleProgress(
    private val page: PlayerPage, private val reader: BookReader, private val item: Article,
    private val toggle: () -> Unit
) {
    private val lines = readingLines(item.body)
    private val ranges = readingRanges(item.body,lines)
    private val mark = BackgroundColorSpan(UiColors.selected)
    private val body = page.text("",18f,UiColors.ink)
    private val label = page.text("",13f)
    private val slider = VideoSeekBar(page.host,null)
    private var picker: ChoicePage? = null
    private var dragging = false
    private var shown = -1
    private val play = Button(page.host,null,0,R.style.Action_Primary).apply {
        setOnClickListener { toggle() }
    }

    init {
        val content = SpannableString(item.body)
        ranges.forEachIndexed { index, range ->
            content.setSpan(object : ClickableSpan() {
                override fun updateDrawState(ds: TextPaint) { ds.isUnderlineText = false }
                override fun onClick(widget: View) { jump(index) }
            },range.first,range.last+1,Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        body.setText(content,TextView.BufferType.SPANNABLE)
        body.setLineSpacing(page.dp(9).toFloat(),1f)
        body.movementMethod = LinkMovementMethod.getInstance()
        page.content.addView(body,MATCH_PARENT,WRAP_CONTENT)
        if (lines.isNotEmpty()) controls()
    }

    private fun controls() {
        slider.max = lines.lastIndex
        slider.isEnabled = lines.size > 1
        slider.contentDescription = "按朗读段落跳转"
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                if (user && dragging) label.text = "第 ${value+1} 段 · ${lines[value]}"
                else if (user) jump(value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                if (slider.cancelled) update() else jump(bar.progress)
            }
        })
        val panel = LinearLayout(page.host).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.panel)
            setPadding(page.dp(14),page.dp(10),page.dp(14),page.dp(8))
        }
        label.maxLines = 1
        label.ellipsize = android.text.TextUtils.TruncateAt.END
        panel.addView(label,MATCH_PARENT,WRAP_CONTENT)
        panel.addView(slider,MATCH_PARENT,page.dp(48))
        val row = LinearLayout(page.host).apply { gravity = Gravity.CENTER_VERTICAL }
        fun add(button: Button) = row.addView(button,LinearLayout.LayoutParams(0,page.dp(52),1f))
        add(page.action("上一段").apply { setOnClickListener { jump(shown-1) } })
        add(play)
        add(page.action("下一段").apply { setOnClickListener { jump(shown+1) } })
        add(page.action("选段").apply { setOnClickListener {
            picker = ChoicePage(page.host,"跳到指定段落",lines.mapIndexed { i,s -> "${i+1} · $s" },shown)
            picker?.show { jump(it) }
        } })
        panel.addView(row,MATCH_PARENT,WRAP_CONTENT)
        page.footer(panel)
        update()
    }

    private fun jump(index: Int) {
        if (index !in lines.indices) return
        shown = -1
        reader.seek(item,index)
        update()
    }

    fun update() {
        if (lines.isEmpty() || dragging) return
        val finished = reader.lastId == item.id && reader.message == "已读完"
        val index = if (finished) lines.lastIndex else reader.offset(item.id).coerceIn(lines.indices)
        val active = reader.active == item.id
        play.text = if (active) "暂停" else if (reader.hasProgress(item.id)) "继续" else "朗读"
        val row = play.parent as LinearLayout
        row.getChildAt(0).isEnabled = index > 0
        row.getChildAt(2).isEnabled = index < lines.lastIndex
        val state = if (reader.lastId == item.id) reader.message else ""
        label.text = if (active) state else "第 ${index+1} / ${lines.size} 段 · " + state.ifBlank { "点正文可定位" }
        slider.progress = index
        if (shown == index) return
        val initial = shown < 0
        shown = index
        val range = ranges[index]
        val text = body.text as Spannable
        text.removeSpan(mark)
        text.setSpan(mark,range.first,range.last+1,Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        body.post {
            val layout = body.layout ?: return@post
            if (shown != index || !body.isAttachedToWindow) return@post
            val y = layout.getLineTop(layout.getLineForOffset(range.first))
            body.requestRectangleOnScreen(Rect(0,y,body.width,y+page.dp(110)),initial)
        }
    }

    fun close() { picker?.dialog?.dismiss() }
}

package app.interpreter.bili

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

internal fun ModelUsage.cacheLabel(): String {
    if (input <= 0 || cached !in 0..input) return "未返回缓存统计"
    val percent = java.lang.String.format(java.util.Locale.ROOT,"%.1f",100.0*cached/input)
    return "命中 $cached / $input（$percent%）"
}

private val bold = Regex("""\*\*([^*\n]+)\*\*""")
private fun formattedAnswer(value: String): CharSequence {
    if ("**" !in value) return value
    val text = SpannableStringBuilder()
    var from = 0
    for (match in bold.findAll(value)) {
        text.append(value,from,match.range.first)
        val start = text.length
        text.append(match.groupValues[1])
        text.setSpan(StyleSpan(Typeface.BOLD),start,text.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        from = match.range.last+1
    }
    return text.append(value,from,value.length)
}

internal class QuestionViews(val context: Context) {
    fun dp(n: Int) = (n*context.resources.displayMetrics.density+.5f).toInt()
    fun label(value: String, size: Int, color: String = "#EDF4FF") = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.parseColor(color))
        setLineSpacing(dp(4).toFloat(),1f)
    }
    fun card(fill: String, corner: Int = 16) = GradientDrawable().apply {
        cornerRadius = dp(corner).toFloat()
        setColor(Color.parseColor(fill))
    }
}

internal class QuestionMessages(context: Context, private val book: (String)->Unit, private val source: (SourceQuote) -> Unit) : BaseAdapter() {
    private val ui = QuestionViews(context)
    private var history = emptyList<QuestionTurn>()
    private var pending = ""
    override fun getCount() = history.size*2 + if (pending.isEmpty()) 0 else 1
    override fun getItemId(position: Int) = position.toLong()
    override fun getItem(position: Int) = history.getOrNull(position/2)
    override fun getViewTypeCount() = 2
    override fun getItemViewType(position: Int) = position%2
    override fun areAllItemsEnabled() = false
    override fun isEnabled(position: Int) = false

    fun submit(state: QuestionState): Boolean {
        if (history === state.conversation.turns && pending == state.asking) return false
        history = state.conversation.turns
        pending = state.asking
        notifyDataSetChanged()
        return true
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = with(ui) {
        val row = convertView as? LinearLayout ?: LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0,dp(7),0,dp(7))
        }
        row.removeAllViews()
        val turn = getItem(position)
        if (position%2 == 0) {
            val bubble = label(turn?.question ?: pending,16,"#DCFDF4").apply {
                background = card("#1C4842")
                setPadding(dp(14),dp(11),dp(14),dp(11))
                maxWidth = (parent.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)*87/100
                setTextIsSelectable(true)
            }
            row.addView(bubble,LinearLayout.LayoutParams(WRAP_CONTENT,WRAP_CONTENT).apply { gravity = Gravity.END })
        } else {
            val answer = requireNotNull(turn).answer
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = card("#1B2331")
                setPadding(dp(14),dp(14),dp(14),dp(11))
            }
            fun section(title: String, value: String, color: String) {
                if (value.isBlank()) return
                if (answer.extension.isNotEmpty()) card.addView(label(title,13,color).apply {
                    setPadding(0,if (card.childCount>0) dp(14) else 0,0,dp(5))
                    setTypeface(null,Typeface.BOLD)
                })
                card.addView(label("",16).apply {
                    text = formattedAnswer(value)
                    setLineSpacing(dp(5).toFloat(),1f)
                    setTextIsSelectable(true)
                })
            }
            section("视频内容",answer.text,"#8DECD8")
            section("模型补充 · 视频外知识",answer.extension,"#FFD598")
            val origin = when {
                answer.text.isEmpty() -> "仅模型补充"
                answer.quotes.isEmpty() -> "未提供可定位的出处"
                else -> "视频内容出处"
            }
            val footer = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            footer.addView(label("$origin  ·  ${answer.scope}",12,"#AABAD0").apply {
                setPadding(0,dp(7),0,dp(5))
            },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            footer.addView(Button(context,null,0,R.style.Action_Link).apply {
                text = "复制"
                contentDescription = "复制这条回答"
                textSize = 13f
                setTextColor(Color.parseColor("#8DECD8"))
                setOnClickListener {
                    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("视频问答",formattedAnswer(answer.copyText()).toString()))
                    if (android.os.Build.VERSION.SDK_INT < 33)
                        android.widget.Toast.makeText(context,"已复制回答",android.widget.Toast.LENGTH_SHORT).show()
                }
            },dp(60),dp(48))
            answer.usage?.let { u ->
                footer.addView(Button(context,null,0,R.style.Action_Link).apply {
                    text = "用量"
                    contentDescription = "查看本次回答用量与缓存命中"
                    textSize = 13f
                    setTextColor(Color.parseColor("#A9C9F9"))
                    setOnClickListener {
                        val stats = buildList {
                            add("输入   ${u.input} token")
                            add("缓存   ${u.cacheLabel()}")
                            if (u.output >= 0) add("输出   ${u.output} token")
                            if (u.reasoning >= 0) add("其中推理   ${u.reasoning} token")
                        }
                        AlertDialog.Builder(context).setTitle("本次回答用量")
                            .setMessage(stats.joinToString("\n")+"\n\n缓存可以复用相同的前文。新问题仍需推理，实际计费以服务商为准。")
                            .setPositiveButton("知道了",null).show()
                    }
                },dp(60),dp(48))
            }
            card.addView(footer,MATCH_PARENT,WRAP_CONTENT)
            card.addView(Button(context,null,0,R.style.Action_Link).apply {
                setText(R.string.book_from_qa)
                setTextColor(Color.parseColor("#FFD373"))
                setOnClickListener { book(answer.copyText()) }
            },WRAP_CONTENT,dp(48))
            if (answer.quotes.isNotEmpty()) {
                val links = LinearLayout(context)
                for (quote in answer.quotes) {
                    links.addView(Button(context,null,0,R.style.Action_Link).apply {
                        text = mediaTime(quote.start)
                        contentDescription = "回看原声 $text"
                        setTextColor(Color.parseColor("#8DECD8"))
                        setTypeface(null,Typeface.BOLD)
                        background = card("#243B40",13)
                        setOnClickListener { source(quote) }
                    },LinearLayout.LayoutParams(WRAP_CONTENT,dp(48)).apply { marginEnd = dp(6) })
                }
                card.addView(HorizontalScrollView(context).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(links)
                },MATCH_PARENT,WRAP_CONTENT)
            }
            row.addView(card,MATCH_PARENT,WRAP_CONTENT)
        }
        row
    }
}

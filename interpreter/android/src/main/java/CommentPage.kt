package app.interpreter.bili

import android.app.Activity
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class CommentPage(private val host: Activity) {
    private var original: PlayerPage? = null
    fun close() { original?.dialog?.dismiss() }

    fun originals(report:CommentReport, selected:List<Int>?) {
        val summary = CommentSummary(report.rows)
        val ids=selected?.sorted() ?: (1..summary.rows.size).toList()
        val detail=PlayerPage(host,"评论原文 · ${ids.size} 条")
        original=detail
        detail.dialog.setOnDismissListener { original=null }
        val date=SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.CHINA)
        val list=ListView(host)
        list.adapter=object:BaseAdapter() {
            override fun getCount()=ids.size
            override fun getItem(position:Int)=summary.rows[ids[position]-1]
            override fun getItemId(position:Int)=getItem(position).id
            override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
                val c=getItem(position)
                val view=(convertView as? TextView) ?: detail.text("",16f,UiColors.ink).apply {
                    setPadding(detail.dp(18),detail.dp(14),detail.dp(18),detail.dp(14))
                    movementMethod=LinkMovementMethod.getInstance()
                }
                val value=SpannableStringBuilder()
                value.append("#${ids[position]}  ${c.author}")
                if (c.pinned) value.append(" · 置顶")
                summary.numbers[c.parent]?.let { value.append(" · 回复 #$it") }
                value.append("\n${c.video} · ${date.format(Date(c.time*1000))} · ${c.likes} 赞\n")
                value.setSpan(android.text.style.ForegroundColorSpan(UiColors.muted),0,value.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                value.append(c.text)
                c.pictures.forEachIndexed { i,url ->
                    val start=value.length
                    value.append("  [原图 ${i+1}]")
                    value.setSpan(URLSpan(url),start,value.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                view.text=value
                return view
            }
        }
        detail.replaceBody(list)
        detail.show()
    }
}

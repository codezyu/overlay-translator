package app.interpreter.bili

import android.app.Activity
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.URLSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.*
import android.webkit.CookieManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal class CommentPage(private val host: Activity, private val settings: QuestionPreferences) {
    private val page = PlayerPage(host,"评论总结")
    private val status = page.text("正在读取评论…",14f)
    private val action = Button(host,null,0,R.style.Action_Primary)
    private var original: PlayerPage? = null
    @Volatile private var closed = false

    fun close() = page.dialog.dismiss()
    private fun update(block:()->Unit) = host.runOnUiThread {
        if (!closed && !host.isDestroyed && !host.isFinishing) block()
    }

    fun show(link:String, selected:Clip?, onClose:()->Unit) {
        page.dialog.setOnDismissListener { closed=true; original?.dialog?.dismiss(); onClose() }
        page.content.addView(status)
        page.content.addView(action,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin=page.dp(14) })
        action.text="重新读取"
        action.setOnClickListener { load(link,selected) }
        page.show()
        load(link,selected)
    }

    private fun load(link:String, selected:Clip?) {
        action.visibility=View.GONE
        status.text="正在读取评论…"
        val cookie=CookieManager.getInstance().getCookie(Bili.api+"/x/v2/reply/main")
        kotlin.concurrent.thread(name="video-comments") {
            try {
                val ids = when {
                    selected == null -> listOf(Bili.commentVideo(link))
                    selected.wholeCollection -> PartCatalog.fetch(selected.id).scopeFor(selected)
                        .parts.map { it.clip.id }.distinct()
                    else -> listOf(selected.id)
                }
                val threads = ids.mapIndexed { index,bv ->
                    var calls=0
                    readComments(bv) { path ->
                        if (closed) throw TaskCancelled()
                        if (++calls==1 || calls%5==0) update {
                            status.text="正在核对主评论和楼中楼 · 视频 ${index+1}/${ids.size} · 第 $calls 次读取"
                        }
                        Bili.commentData(bv,path,cookie)
                    }
                }
                val summary=CommentSummary(threads.flatMap { it.rows })
                val options=settings.options()
                val batches=runCatching { summary.batches(options.context.inputBudget).size }
                update { review(threads,summary,options,batches) }
            } catch (e:Exception) {
                update {
                    status.text="未能完整读取评论 · ${analysisFailure(e)}"
                    action.visibility=View.VISIBLE
                }
            }
        }
    }

    private fun review(threads: List<CommentThread>,summary:CommentSummary,options:QuestionOptions,batchCount:Result<Int>) {
        val rows=summary.rows
        val count=rows.size
        val replies=rows.count { it.root!=0L }
        val images=rows.sumOf { it.pictures.size }
        val complete=threads.all { it.complete }
        val scope=if (threads.size==1) threads.first().title + "\n同一 BV 的所有分 P 共用评论区" else "合集 · ${threads.size} 个视频"
        val coverage="已读取 $count / ${threads.sumOf { it.expected }} 条 · 主评论 ${count-replies} · 回复 $replies"
        val detail=if (images>0) "\n有 $images 张附图，保留原图链接，仅总结文字。" else ""
        status.text=buildString {
            append(scope).append("\n").append(coverage).append(detail)
            if (!complete) append("\n数量未对齐或分页未结束，暂不生成总结。请检查 B 站登录状态后重试。")
            else if (count==0) append("\n暂无可见评论")
        }
        if (count>0) page.end.apply {
            visibility=View.VISIBLE
            text=if (complete) "全部原文" else "已读原文"
            setOnClickListener { originals(summary,null) }
        }
        action.visibility=View.VISIBLE
        if (!complete || count==0) return
        if (options.account==null) {
            status.append("\n请先在「设置 → 问答与听书设置」选择文本服务。")
            action.visibility=View.GONE
            return
        }
        val info=page.text("",14f)
        page.content.addView(info)
        val batches=batchCount.getOrElse {
            info.text=it.message
            action.visibility=View.GONE
            return
        }
        info.text="将把评论文本分 $batches 批交给 ${options.model} 归纳，可能产生费用。返回会停止任务。"
        action.text="生成分类总结"
        action.setOnClickListener {
            action.visibility=View.GONE
            kotlin.concurrent.thread(name="comment-summary") {
                try {
                    val points=options.commentPoints(summary,{closed}) { i,n ->
                        update { info.text="正在分类和核对编号 · 第 $i / $n 批" }
                    }
                    update {
                        info.text="已核对 $count 条评论的编号。点任一要点查看对应原文。"
                        render(summary,points)
                    }
                } catch (e:Exception) {
                    update {
                        info.text="总结未完成 · ${analysisFailure(e)}。可查看全部原文。"
                        action.visibility=View.VISIBLE
                        action.text="重新生成"
                    }
                }
            }
        }
    }

    private fun render(summary: CommentSummary, points: List<CommentPoint>) {
        val groups=points.groupBy { it.category }.toSortedMap()
        for ((category,items) in groups) {
            val size=items.sumOf { it.numbers.size }
            page.content.addView(page.text("${commentCategories[category]} · $size 条",18f,UiColors.ink).apply {
                setTypeface(null,Typeface.BOLD)
                setPadding(0,page.dp(20),0,page.dp(6))
            })
            for (point in items) {
                val box=LinearLayout(host).apply {
                    orientation=LinearLayout.VERTICAL
                    background=page.tile()
                    setPadding(page.dp(14),page.dp(12),page.dp(14),page.dp(12))
                    addView(page.text(point.summary,16f,UiColors.ink))
                    addView(page.text("原文  "+point.numbers.joinToString("  ") { "#$it" },13f,UiColors.accent))
                    setOnClickListener { originals(summary,point.numbers) }
                }
                page.content.addView(box,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin=page.dp(8) })
            }
        }
    }

    private fun originals(summary:CommentSummary, selected:List<Int>?) {
        val ids=selected?.sorted() ?: (1..summary.rows.size).toList()
        val detail=PlayerPage(host,"评论原文 · ${ids.size} 条")
        original=detail
        val date=SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.CHINA)
        val list=ListView(host)
        list.adapter=object:BaseAdapter() {
            override fun getCount()=ids.size
            override fun getItem(position:Int)=summary.rows[ids[position]-1]
            override fun getItemId(position:Int)=getItem(position).id
            override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
                val c=getItem(position)
                val view=(convertView as? TextView) ?: detail.text("",16f,UiColors.ink).apply {
                    setPadding(page.dp(18),page.dp(14),page.dp(18),page.dp(14))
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

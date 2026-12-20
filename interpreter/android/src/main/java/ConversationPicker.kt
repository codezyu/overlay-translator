package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputFilter
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.BaseAdapter

// Rows only hold short titles and counts. Messages are read for the selected chat.
internal class ConversationPicker(private val host: Activity) {
    private val ui = QuestionViews(host)
    private var active: PlayerPage? = null
    fun dismiss() { active?.dialog?.dismiss() }

    fun row(r: QuestionRecord, video: Boolean, selected: Boolean, open: () -> Unit,
            remove: () -> Unit): View = with(ui) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = card(if (selected) "#1C3939" else "#1B2331")
            setPadding(dp(14),dp(12),dp(6),dp(12))
        }
        if (r.unread) row.addView(View(context).apply {
            background = card("#52E2AB",5)
            contentDescription = "未读"
            setOnClickListener { open() }
        },LinearLayout.LayoutParams(dp(9),dp(9)).apply { marginEnd=dp(9) })
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(48)
            addView(label(if (video) r.clip.title else r.title,16).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val detail = when {
                video -> "${r.count} 轮 · ${r.title}"
                selected -> "当前对话  ·  ${r.count} 轮"
                else -> "${r.count} 轮问答"
            }
            addView(label(detail,13,if (selected) "#6DE3C5" else "#B2C5DE").apply {
                maxLines=1
                ellipsize=TextUtils.TruncateAt.END
                setPadding(0,dp(5),0,0)
            })
            setOnClickListener { open() }
        }
        row.addView(box,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
        row.addView(Button(host,null,0,R.style.Action_Link).apply {
            text = "删除"
            contentDescription = if (video) "删除此视频的全部问答" else "删除对话 ${r.title}"
            setTextColor(Color.parseColor("#F1ABA9"))
            setOnClickListener { remove() }
        },WRAP_CONTENT,dp(48))
        row
    }

    fun show(records: List<QuestionRecord>, selected: String? = null, open: (QuestionRecord) -> Unit,
             create: (() -> Unit)? = null, remove: (QuestionRecord) -> Unit) {
        dismiss()
        val video = selected == null
        val page = PlayerPage(host,if (video) "全部问答视频" else "切换对话")
        active = page
        val items = ListView(host).apply {
            setPadding(ui.dp(15),0,ui.dp(15),ui.dp(12))
            divider = null
            dividerHeight = ui.dp(8)
            adapter = object : BaseAdapter() {
                override fun getCount() = records.size
                override fun getItem(position: Int) = records[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val r = records[position]
                    return row(r,video,r.id == selected,{
                        page.dialog.dismiss()
                        if (r.id != selected) open(r)
                    },{
                        page.dialog.dismiss()
                        remove(r)
                    })
                }
            }
        }
        if (create != null) page.end.apply {
            visibility = View.VISIBLE
            text = "新对话"
            setOnClickListener { page.dialog.dismiss(); create() }
        }
        page.dialog.setOnDismissListener { active = null }
        page.replaceBody(items)
        page.show()
    }

    fun rename(name: String, done: (String) -> Unit) {
        val edit = EditText(host).apply {
            setSingleLine()
            setText(name)
            selectAll()
            filters = arrayOf(InputFilter.LengthFilter(48))
            hint = "对话名称"
        }
        AlertDialog.Builder(host).setTitle("重命名对话").setView(edit)
            .setPositiveButton("保存") { _,_ -> edit.text.toString().trim().takeIf { it.isNotBlank() }?.let(done) }
            .setNegativeButton("取消",null).show()
    }

    fun confirm(label: String, detail: String, action: () -> Unit) {
        AlertDialog.Builder(host).setTitle(label+"？").setMessage(detail)
            .setPositiveButton(label) { _,_ -> action() }
            .setNegativeButton("取消",null).show()
    }
}

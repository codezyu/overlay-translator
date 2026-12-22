package app.interpreter.bili

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

internal fun PlayerPage.tile(selected: Boolean = false) = GradientDrawable().apply {
    cornerRadius = dp(15).toFloat()
    setColor(Color.parseColor(if (selected) "#173934" else "#1B2331"))
    if (selected) setStroke(dp(1),Color.parseColor("#429A89"))
}

// One searchable, recycled list for catalogues, episode selection and role voices.
internal class ChoicePage(host: Activity, title: String, private val labels: List<String>, current: Int,
                          note: String? = null) {
    val page = PlayerPage(host,title)
    val dialog = page.dialog
    val footer = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    private val list = ListView(host)
    private var indices = labels.indices.toList()
    private var selected = current
    private val adapter = object : BaseAdapter() {
        override fun getCount() = indices.size
        override fun getItem(position: Int) = indices[position]
        override fun getItemId(position: Int) = getItem(position).toLong()
        override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
            val index = getItem(position)
            val active = index == selected
            return (convert as? TextView ?: page.text("",15f).apply {
                gravity = Gravity.CENTER_VERTICAL
                minHeight = page.dp(58)
                setPadding(page.dp(16),page.dp(13),page.dp(16),page.dp(13))
            }).apply {
                text = if (active) "✓   "+labels[index] else labels[index]
                setTextColor(Color.parseColor(if (active) "#91F1D9" else "#E5EBF6"))
                setTypeface(null,if (active) Typeface.BOLD else Typeface.NORMAL)
                background = page.tile(active)
                isSelected = active
            }
        }
    }
    init {
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(page.dp(16),0,page.dp(16),page.dp(12))
        }
        if (note != null) body.addView(page.text(note,13f).apply { setPadding(0,0,0,page.dp(12)) })
        if (labels.size >= 9) {
            val search = EditText(host).apply {
                hint = "搜索名称或编号 · 共 ${labels.size} 项"
                setSingleLine()
                textSize = 15f
                background = page.tile()
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#A6B4C8"))
                setPadding(page.dp(14),0,page.dp(14),0)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {}
                    override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        val query = s.toString().trim()
                        indices = labels.indices.filter { labels[it].contains(query,true) }
                        adapter.notifyDataSetChanged()
                        list.setSelection(if (query.isEmpty()) selected.coerceAtLeast(0) else 0)
                    }
                })
            }
            body.addView(search,LinearLayout.LayoutParams(MATCH_PARENT,page.dp(48)).apply { bottomMargin=page.dp(12) })
        }
        list.adapter = adapter
        list.divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        list.dividerHeight = page.dp(7)
        val empty = page.text("没有匹配的选项",15f).apply { gravity = Gravity.CENTER }
        body.addView(empty,LinearLayout.LayoutParams(MATCH_PARENT,0,1f))
        list.emptyView = empty
        body.addView(list,LinearLayout.LayoutParams(MATCH_PARENT,0,1f))
        body.addView(footer,MATCH_PARENT,WRAP_CONTENT)
        page.replaceBody(body)
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    }
    fun show(closeOnSelect: Boolean = true, choose: (Int)->Unit) {
        list.setOnItemClickListener { _,_,position,_ ->
            selected = indices[position]
            if (closeOnSelect) dialog.dismiss() else adapter.notifyDataSetChanged()
            choose(selected)
        }
        page.show()
        if (selected >= 0) list.setSelectionFromTop(selected,page.dp(48))
    }
}

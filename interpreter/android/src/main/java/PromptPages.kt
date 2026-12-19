package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.*
import android.widget.EditText

fun Activity.promptPages(draft: MutableMap<PromptTask,PromptProfile>, tasks: List<PromptTask>) {
    val menu = PlayerPage(this,"提示词")
    menu.content.addView(menu.text("选择任务后可切换预设或保存自己的版本。返回「字幕与翻译选项」后点「保存」生效。",14f))
    for (task in tasks) {
        val row = menu.action("").apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.button)
            setPadding(menu.dp(16),menu.dp(16),menu.dp(16),menu.dp(16))
        }
        fun refresh() { row.text = task.title + "　·　" + task.displayName(draft[task]?.selected ?: "默认") + "　›" }
        refresh()
        menu.content.addView(row,android.widget.LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = menu.dp(12) })
        row.setOnClickListener {
            val page = PlayerPage(this,task.title)
            var profile = draft[task] ?: PromptProfile()
            var active = profile.selected
            val picker = page.action("")
            val name = EditText(this).apply { hint = "自定义配置名称"; setSingleLine() }
            val body = EditText(this).apply {
                gravity = Gravity.TOP or Gravity.START
                hint = "输入提示词"
                minLines = 6
                setTextSize(16f)
                setBackgroundResource(R.drawable.panel)
                setPadding(page.dp(14),page.dp(14),page.dp(14),page.dp(14))
            }
            val remove = page.action("删除此自定义配置")
            fun showChoice(key: String) {
                active = key
                picker.text = "当前配置　·　${task.displayName(key)}　⌄"
                name.setText(if (key in profile.custom) key else "")
                body.setText(profile.choices(task).getValue(key))
                remove.visibility = if (key in profile.custom) View.VISIBLE else View.GONE
            }
            fun select(key: String) {
                if (body.text.toString() == profile.choices(task)[active] && name.text.toString() == (if (active in profile.custom) active else "")) showChoice(key)
                else AlertDialog.Builder(this).setMessage("放弃本页未应用的编辑？")
                    .setPositiveButton("切换") { _,_ -> showChoice(key) }.setNegativeButton("取消",null).show()
            }
            picker.setOnClickListener {
                val names = profile.choices(task).keys.toTypedArray()
                AlertDialog.Builder(this).setTitle("选择配置").setSingleChoiceItems(names.map(task::displayName).toTypedArray(),names.indexOf(active)) { dialog,i ->
                    dialog.dismiss()
                    if (names[i] != active) select(names[i])
                }.show()
            }
            page.content.apply {
                addView(picker,MATCH_PARENT,WRAP_CONTENT)
                addView(page.text("编辑预设后请填写新名称。编辑自定义配置时，保留名称会更新原配置，换名可另存。",14f))
                addView(name,MATCH_PARENT,WRAP_CONTENT)
                addView(body,MATCH_PARENT,WRAP_CONTENT)
                addView(page.text("应用自动附加字幕编号、上下文和 JSON 格式要求。配置仅在对应的模型任务开启时使用。",13f))
                addView(page.action("恢复默认").apply { setOnClickListener { select("默认") } })
                addView(remove)
            }
            remove.setOnClickListener {
                AlertDialog.Builder(this).setMessage("删除「$active」并使用默认提示词？")
                    .setPositiveButton("删除") { _,_ ->
                        profile = PromptProfile(custom = profile.custom - active)
                        showChoice("默认")
                    }.setNegativeButton("取消",null).show()
            }
            page.end.apply {
                text = "应用"
                visibility = View.VISIBLE
                setOnClickListener {
                    val key = name.text.toString().trim()
                    val value = body.text.toString().trim()
                    when {
                        value.isEmpty() -> body.error = "提示词不能为空"
                        key.isEmpty() && task.presets[active] != value -> name.error = "请为自定义配置命名"
                        key in task.presets || (key != active && key in profile.custom) -> name.error = "名称已存在，请换一个"
                        else -> {
                            draft[task] = if (key.isEmpty()) profile.copy(selected=active)
                                else PromptProfile(key,profile.custom + (key to value))
                            refresh()
                            page.dialog.dismiss()
                        }
                    }
                }
            }
            showChoice(active)
            page.show()
        }
    }
    menu.show()
}

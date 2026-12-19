package app.interpreter.bili

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.*
import android.view.ViewGroup.LayoutParams.*

fun Activity.castPage(engine: MultiSpeakerEngine) {
    val page = PlayerPage(this,"说话人设置")
    val root = page.content
    val old = engine.config
    fun note(text: String) = root.addView(page.text(text,14f).apply { setPadding(0,page.dp(8),0,page.dp(8)) })
    fun select(items: List<String>, index: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@castPage,android.R.layout.simple_spinner_dropdown_item,items)
        setSelection(index)
        minimumHeight = page.dp(50)
        root.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    fun field(title: String, value: String) = EditText(this).apply {
        hint = title
        setText(value)
        root.addView(this,MATCH_PARENT,WRAP_CONTENT)
    }
    note(if (engine.hasVideo()) "设置只用于当前视频的这个分 P，保存后立即重新分析。" else "当前未载入字幕，保存为新视频的默认配置。")
    note("分析方式")
    val modes = if (engine.canAnalyse("")) CastMode.entries else listOf(CastMode.LOCAL)
    val mode = select(modes.map { it.title },modes.indexOf(old.mode).coerceAtLeast(0))
    val aiNote = page.text("AI 会将字幕原文、角色信息和背景发送到 OpenCode Go，消耗额度。声纹留在本机。账号与提示词在「字幕与翻译选项」中选择。",14f)
    root.addView(aiNote)
    val model = field("角色模型 ID，留空用所选 Go 配置",old.model)
    val picker = GoPicker(page).button(root,model)
    note("说话人数")
    val pairs = listOf(1 to 12,1 to 1,2 to 2,3 to 3,2 to 4)
    val index = if (old.types.isNotEmpty()) 6 else pairs.indexOf(old.min to old.max).let { if (it < 0) 5 else it }
    val count = select(listOf("自动","1 人","2 人","3 人","2～4 人","自定义范围","按男女数量"),index)
    fun pair(a: String,b: String,x: Int,y: Int): Pair<LinearLayout,List<EditText>> {
        val row = LinearLayout(this)
        root.addView(row)
        val inputs = listOf(a to x,b to y).map { (title,n) ->
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            row.addView(col,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            col.addView(page.text(title,14f))
            EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(n.toString())
                col.addView(this)
            }
        }
        return row to inputs
    }
    val range = pair("至少","最多",old.min,old.max)
    val sex = pair("男声人数","女声人数",if (old.types.isEmpty()) 1 else old.types.count { it=='M' },
        if (old.types.isEmpty()) 1 else old.types.count { it=='F' })
    val order = select(listOf("男声在前","女声在前","自定义顺序"),when {
        old.types.isEmpty() || old.types == old.types.toList().sortedDescending().joinToString("") -> 0
        old.types == old.types.toList().sorted().joinToString("") -> 1
        else -> 2
    })
    val custom = field("按角色顺序填写，如 女男女",old.types.replace('M','男').replace('F','女'))
    val voiceNote = page.text("按性别从当前语音服务或已下载的音色中匹配，优先使用不同声音。数量不足时复用同类声音，手选优先。",14f)
    root.addView(voiceNote)
    note("最多 12 人。下限仅作参考，自动分配最可能的角色，后续随分析修正。角色编号按配置顺序，本地声纹按首次识别顺序匹配。")
    val names = field("角色名按顺序填写，用逗号隔开", (0..(old.names.keys.maxOrNull() ?: -1)).joinToString("，") { old.names[it].orEmpty() })
    val background = field("背景，例如女主持人采访一位男嘉宾",old.background)
    fun update() {
        fun View.visible(on: Boolean) { visibility = if (on) View.VISIBLE else View.GONE }
        val ai = modes[mode.selectedItemPosition] != CastMode.LOCAL
        listOf(aiNote,model,picker,background).forEach { it.visible(ai) }
        range.first.visible(count.selectedItemPosition == 5)
        val byGender = count.selectedItemPosition == 6
        listOf(sex.first,order,voiceNote).forEach { it.visible(byGender) }
        custom.visible(byGender && order.selectedItemPosition == 2)
    }
    val listener = object : AdapterView.OnItemSelectedListener {
        override fun onNothingSelected(parent: AdapterView<*>?) {}
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = update()
    }
    listOf(mode,count,order).forEach { it.onItemSelectedListener = listener }
    update()
    page.end.apply {
        text = "保存"
        visibility = View.VISIBLE
        setOnClickListener {
            fun message(s: String) = Toast.makeText(this@castPage,s,Toast.LENGTH_LONG).show()
            val kind = modes[mode.selectedItemPosition]
            val modelId = model.text.toString().trim()
            var types = ""
            val (low,high) = when (val n = count.selectedItemPosition) {
                5 -> range.second.map { it.text.toString().toIntOrNull() ?: -1 }.let { it[0] to it[1] }
                6 -> {
                    val (m,f) = sex.second.map { it.text.toString().toIntOrNull() ?: -1 }
                    if (m !in 0..12 || f !in 0..12 || m+f !in 1..12) return@setOnClickListener message("男女合计应为 1～12 人")
                    types = when (order.selectedItemPosition) {
                        0 -> "M".repeat(m)+"F".repeat(f)
                        1 -> "F".repeat(f)+"M".repeat(m)
                        else -> custom.text.toString().trim().replace('男','M').replace('女','F')
                    }
                    if (types.length != m+f || types.count { it=='M' } != m || types.count { it=='F' } != f)
                        return@setOnClickListener message("顺序与男女数量不符")
                    m+f to m+f
                }
                else -> pairs[n]
            }
            if (low !in 1..high || high > 12) return@setOnClickListener message("请填写 1～12 的有效范围")
            if (high > 1 && kind != CastMode.LOCAL && !engine.canAnalyse(modelId))
                return@setOnClickListener message("请在「字幕与翻译选项」给说话人分析选择 Go 配置")
            val titles = names.text.toString().split('，',',').mapIndexedNotNull { i,name ->
                name.trim().takeIf { it.isNotBlank() }?.let { i to it }
            }.toMap()
            if (titles.keys.any { it >= high }) return@setOnClickListener message("角色名数量超过上限")
            engine.configure(CastConfig(kind,low,high,types,background.text.toString().trim(),modelId,titles))
            page.dialog.dismiss()
        }
    }
    page.show()
}

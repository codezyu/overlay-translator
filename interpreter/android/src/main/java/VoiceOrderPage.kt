package app.interpreter.bili

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout

internal fun Activity.voiceOrderPage(engine: MultiSpeakerEngine) {
    val page = PlayerPage(this,"音色优先级")
    val available = engine.voiceChoices()
    val custom = engine.voiceOrder().keys.toMutableSet()
    val order = VoiceType.entries.associateWith { type ->
        (engine.voiceOrder()[type] ?: engine.suggestedOrder(type)).filter { it in available[type].orEmpty() }.toMutableList()
    }
    var unknown = engine.unknownPreference
    val layout = page.content
    layout.addView(page.text("识别到男声或女声后，从上到下选用，尽量给不同角色分配不同音色。手动指定优先。",14f))
    fun draw() {
        while (layout.childCount > 1) layout.removeViewAt(1)
        layout.addView(page.action("性别未知时 · " + (unknown?.title ?: "自动") + "  ›").apply {
            setOnClickListener {
                val types = listOf(null,VoiceType.M,VoiceType.F)
                android.app.AlertDialog.Builder(this@voiceOrderPage).setTitle("性别未知时优先使用")
                    .setSingleChoiceItems(arrayOf("自动","男声","女声"),types.indexOf(unknown)) { dialog,index ->
                        unknown = types[index]
                        dialog.dismiss()
                        draw()
                    }.show()
            }
        })
        layout.addView(page.text("单人、未识别的语句和关闭角色识别时都按此偏好选音。自动优先使用自定义列表，两组都有时先用男声。",13f))
        for ((type,voices) in order) {
            val group = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(page.dp(12),page.dp(6),page.dp(12),page.dp(12))
                background = page.tile()
            }
            layout.addView(group,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin=page.dp(16) })
            val header = LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
            group.addView(header)
            header.addView(page.text(type.title + if (type in custom) " · 自定义" else " · 自动",17f,UiColors.ink).apply {
                setTypeface(null,Typeface.BOLD)
            },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            val choices = available[type].orEmpty().filterNot { it in voices }
            header.addView(page.action("＋ 添加").apply {
                isEnabled = choices.isNotEmpty()
                alpha = if (isEnabled) 1f else .4f
                setOnClickListener {
                    ChoicePage(this@voiceOrderPage,"添加${type.title}",choices.map(engine::voiceLabel),-1,
                        "可选已下载的音色、已标注男女声的个人收藏及已配置的云端音色。云端合成可能收费。").show {
                        custom.add(type)
                        voices.add(choices[it])
                        draw()
                    }
                }
            })
            if (voices.isEmpty()) group.addView(page.text(if (choices.isEmpty())
                "暂无可用音色，请先下载音色或收藏已标注的个人音色。" else "使用自动匹配 · 添加音色可指定首选和备选",13f))
            for ((index,voice) in voices.withIndex()) {
                val row = LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
                group.addView(row,MATCH_PARENT,WRAP_CONTENT)
                row.addView(page.text((index+1).toString(),16f,if (index==0) UiColors.accent else UiColors.muted),page.dp(24),WRAP_CONTENT)
                val name = engine.voiceLabel(voice)
                row.addView(page.text(name,14f,UiColors.ink).apply { setPadding(0,page.dp(10),0,page.dp(10)) },
                    LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
                fun action(symbol: String,label: String,enabled: Boolean,run: ()->Unit) {
                    row.addView(page.action(symbol).apply {
                        textSize=19f
                        setPadding(0,0,0,0)
                        contentDescription = label+name
                        isEnabled=enabled
                        alpha=if (enabled) 1f else .2f
                        setOnClickListener { run(); if (voices.isEmpty()) custom.remove(type) else custom.add(type); draw() }
                    },page.dp(48),page.dp(48))
                }
                action("↑","上移",index>0) { java.util.Collections.swap(voices,index,index-1) }
                action("↓","下移",index<voices.lastIndex) { java.util.Collections.swap(voices,index,index+1) }
                action("×","移出优先级",true) { voices.removeAt(index) }
            }
        }
        layout.addView(page.text("移出列表只取消优先使用。列表用尽时自动匹配其他音色，不会删除音色包。",13f)
            .apply { setPadding(0,page.dp(18),0,0) })
        layout.addView(page.action("恢复自动匹配").apply {
            setOnClickListener { unknown=null; custom.clear(); order.forEach { (type,list) -> list.clear(); list.addAll(engine.suggestedOrder(type)) }; draw() }
        })
    }
    page.end.apply {
        visibility = View.VISIBLE
        text = "保存"
        setOnClickListener { engine.setVoiceOrder(order.filterKeys { it in custom },unknown); page.dialog.dismiss() }
    }
    draw()
    page.show()
}

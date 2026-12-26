package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.widget.Button
import android.widget.TextView

private enum class Appearance(val label: String, val theme: Int) {
    SYSTEM("跟随系统 · 浅色 A / 深色 D", R.style.VoiceTheme),
    APRICOT("A　奶油白 × 杏橙", R.style.VoiceApricot),
    INDIGO("B　雾白 × 靛蓝", R.style.VoiceIndigo),
    BERRY("C　浅藕粉 × 桑葚", R.style.VoiceBerry),
    AMBER("D　墨黑 × 琥珀", R.style.VoiceAmber)
}

private fun Activity.appearance(): Appearance {
    val key = getSharedPreferences("appearance",0).getString("theme",null)
    return Appearance.entries.firstOrNull { it.name == key } ?: Appearance.SYSTEM
}

private fun Activity.preview(choice: Appearance): CharSequence {
    if (choice == Appearance.SYSTEM) return choice.label
    val value = TypedValue()
    ContextThemeWrapper(this,choice.theme).theme.resolveAttribute(R.attr.uiAccent,value,true)
    return SpannableString("●  " + choice.label).apply {
        setSpan(ForegroundColorSpan(value.data),0,1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}

// MainActivity is singleTask. Snapshot only color values, never keep an Activity.
internal object UiColors {
    var style = R.style.VoiceTheme
        private set
    private lateinit var colors: Map<Int,Int>
    private val attrs = listOf(
        R.attr.uiCanvas, R.attr.uiInk, R.attr.uiPanel, R.attr.uiControl, R.attr.uiSelected,
        R.attr.uiAccent, R.attr.uiMuted, R.attr.uiWarning, R.attr.uiError, R.attr.uiInfo, R.attr.uiViolet
    )
    fun install(host: Activity) {
        style = host.appearance().theme
        host.setTheme(style)
        val value = TypedValue()
        colors = attrs.associateWith {
            check(host.theme.resolveAttribute(it,value,true))
            value.data
        }
    }
    val canvas get() = colors.getValue(R.attr.uiCanvas)
    val ink get() = colors.getValue(R.attr.uiInk)
    val panel get() = colors.getValue(R.attr.uiPanel)
    val control get() = colors.getValue(R.attr.uiControl)
    val selected get() = colors.getValue(R.attr.uiSelected)
    val accent get() = colors.getValue(R.attr.uiAccent)
    val muted get() = colors.getValue(R.attr.uiMuted)
    val warning get() = colors.getValue(R.attr.uiWarning)
    val error get() = colors.getValue(R.attr.uiError)
    val info get() = colors.getValue(R.attr.uiInfo)
    val violet get() = colors.getValue(R.attr.uiViolet)
}

internal fun Activity.bindAppearance(hasSession: () -> Boolean) {
    val summary = findViewById<TextView>(R.id.appearance_summary)
    fun showChoice(choice: Appearance) {
        summary.text = choice.label + if (choice.theme != UiColors.style) " · 下次打开生效" else ""
    }
    showChoice(appearance())
    findViewById<Button>(R.id.appearance).setOnClickListener {
        val choices = Appearance.entries
        AlertDialog.Builder(this).setTitle("外观主题")
            .setSingleChoiceItems(choices.map { preview(it) }.toTypedArray(),appearance().ordinal) { dialog, index ->
                dialog.dismiss()
                val choice = choices[index]
                fun save() {
                    getSharedPreferences("appearance",0).edit().putString("theme",choice.name).apply()
                    showChoice(choice)
                }
                if (choice.theme == UiColors.style) save()
                else if (!hasSession()) {
                    save()
                    recreate()
                } else {
                    AlertDialog.Builder(this).setTitle("应用新主题")
                        .setMessage("立即应用会重新打开同传并中断当前播放。也可以等下次启动时生效。")
                        .setPositiveButton("立即应用") { _,_ -> save(); recreate() }
                        .setNeutralButton("下次启动") { _,_ -> save() }
                        .setNegativeButton("取消",null).show()
                }
            }.setNegativeButton("取消",null).show()
    }
}

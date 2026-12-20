package app.interpreter.bili

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.view.Window
import android.widget.*

class PlayerPage(val host: Activity, name: String) {
    fun dp(n: Int) = (n * host.resources.displayMetrics.density).toInt()
    val dialog = Dialog(host,android.R.style.Theme_Material_NoActionBar)
    private val root = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#10141D"))
        fitsSystemWindows = true
    }
    val content = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18),dp(4),dp(18),dp(32))
    }
    fun text(value: String, size: Float, color: String = "#B3C0D4") = TextView(host).apply {
        text = value
        textSize = size
        setTextColor(Color.parseColor(color))
        setLineSpacing(dp(3).toFloat(),1f)
    }
    fun action(value: String) = Button(host,null,0,R.style.Action_Link).apply {
        text = value
        setTextColor(Color.parseColor("#6DE3C5"))
    }
    val end = action("").apply { visibility = View.GONE }
    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val top = LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6),dp(6),dp(10),dp(6))
            addView(action("返回").apply { setOnClickListener { dialog.dismiss() } })
            addView(text(name,19f,"#F5F8FF").apply {
                gravity = Gravity.CENTER
                setTypeface(null,Typeface.BOLD)
            },LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            addView(end)
        }
        root.addView(top,MATCH_PARENT,WRAP_CONTENT)
        root.addView(ScrollView(host).apply { addView(content); isVerticalScrollBarEnabled = false },
            LinearLayout.LayoutParams(MATCH_PARENT,0,1f))
        dialog.setContentView(root)
    }
    fun replaceBody(view: View) {
        root.removeViewAt(1)
        root.addView(view,LinearLayout.LayoutParams(MATCH_PARENT,0,1f))
    }
    fun show() {
        dialog.show()
        dialog.window?.apply {
            setLayout(MATCH_PARENT,MATCH_PARENT)
            statusBarColor = Color.parseColor("#10141D")
            navigationBarColor = statusBarColor
        }
    }
}

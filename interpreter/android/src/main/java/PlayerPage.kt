package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.*
import android.view.Window
import android.widget.*
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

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

fun Activity.historyPage(history: VideoHistory, open: (HistoryEntry) -> Unit) {
    val page = PlayerPage(this,"历史记录")
    val pool = Executors.newFixedThreadPool(2)
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val clock = DateTimeFormatter.ofPattern("HH:mm")
    val date = DateTimeFormatter.ofPattern("yyyy 年 M 月 d 日")
    fun dp(n: Int) = page.dp(n)
    fun render() {
        val list = page.content
        list.removeAllViews()
        val entries = history.list()
        page.end.visibility = if (entries.isEmpty()) View.INVISIBLE else View.VISIBLE
        if (entries.isEmpty()) {
            list.addView(page.text("还没有观看记录",19f,"#F3F6FC").apply {
                gravity = Gravity.CENTER; setPadding(0,dp(120),0,dp(10))
            })
            list.addView(page.text("打开过的视频会出现在这里，可保留最近 30 条。",14f).apply { gravity = Gravity.CENTER })
        }
        var previous: String? = null
        for (item in entries) {
            val instant = Instant.ofEpochMilli(item.time).atZone(zone)
            val group = when {
                item.time <= 0 -> "更早"
                instant.toLocalDate() == today -> "今天"
                instant.toLocalDate() == today.minusDays(1) -> "昨天"
                else -> date.format(instant)
            }
            if (previous != group) {
                list.addView(page.text(group,15f,"#6DE3C5").apply {
                    setPadding(0,dp(20),0,dp(6)); setTypeface(null,Typeface.BOLD)
                })
                previous = group
            }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10),dp(12),0,dp(12))
                setBackgroundResource(R.drawable.button)
                setOnClickListener { page.dialog.dismiss(); open(item) }
            }
            val cover = ImageView(this).apply {
                background = GradientDrawable().apply { cornerRadius = dp(9).toFloat(); setColor(Color.parseColor("#192331")) }
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageResource(R.drawable.wave)
            }
            row.addView(cover,dp(82),dp(60))
            val url = item.cover.replaceFirst("http://","https://")
            if (Regex("""https://i[0-9]+\.hdslb\.com/[A-Za-z0-9/_-]+\.(jpg|jpeg|png|webp)""").matches(url)) {
                pool.execute {
                    val bitmap = runCatching {
                        val c = URL("$url@240w_160h_1c.webp").openConnection() as HttpURLConnection
                        try {
                            c.connectTimeout = 4000; c.readTimeout = 5000; c.instanceFollowRedirects = false
                            c.inputStream.use { BitmapFactory.decodeStream(it) }
                        } finally { c.disconnect() }
                    }.getOrNull()
                    if (bitmap != null) runOnUiThread {
                        if (cover.isAttachedToWindow) {
                            cover.scaleType = ImageView.ScaleType.CENTER_CROP
                            cover.setImageBitmap(bitmap)
                        }
                    }
                }
            }
            val part = Regex("""^P[0-9]+ · """).find(item.title)?.value.orEmpty()
            val title = item.title.removePrefix(part).ifBlank { item.bvid }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12),0,0,0)
                addView(page.text(title,15f,"#F3F6FC").apply {
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                })
                val saved = history.position(item.bvid,item.cid)
                val detail = if (saved > 0) "上次看到 " + mediaTime(saved) else if (item.time > 0) clock.format(instant) else item.bvid
                addView(page.text(part + detail,12f).apply {
                    setPadding(0,dp(5),0,0)
                })
            }
            row.addView(info,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            row.addView(page.action("⋮").apply {
                textSize = 24f
                contentDescription = "管理记录 $title"
                setOnClickListener { anchor ->
                    PopupMenu(this@historyPage, anchor).apply {
                        menu.add("删除这条记录")
                        setOnMenuItemClickListener { history.remove(item); render(); true }
                        show()
                    }
                }
            },dp(48),dp(52))
            list.addView(row,LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT).apply { topMargin = dp(8) })
        }
    }
    page.end.text = "清空"
    page.end.setOnClickListener {
        AlertDialog.Builder(this).setMessage("清空全部观看记录？已保存的配音脚本和模型会保留。")
            .setPositiveButton("清空") { _, _ -> history.clear(); render() }.setNegativeButton("取消",null).show()
    }
    page.dialog.setOnDismissListener { pool.shutdownNow() }
    render()
    page.show()
}

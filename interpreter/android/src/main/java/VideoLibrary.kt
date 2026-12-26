package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

internal data class LibraryItem(val link: String, val title: String, val history: HistoryEntry?) {
    private val prefix = Regex("""^P\d+ · """).find(title)?.value.orEmpty()
    val part = prefix.substringBefore(" · ")
    val name = title.removePrefix(prefix).ifBlank { title }
}

internal fun libraryItems(history: List<HistoryEntry>, saved: List<Pair<String,String>>?): List<LibraryItem> {
    val watched = history.map { entry ->
        val link = favoriteLink(Clip(entry.bvid,entry.cid,entry.title),entry.input)
        LibraryItem(link,entry.title,entry)
    }
    if (saved == null) return watched
    val matches = watched.associateBy { it.link }
    return saved.map { (link,title) -> LibraryItem(link,title,matches[link]?.history) }
        .sortedWith(compareBy<LibraryItem> { it.name.lowercase() }.thenBy { it.part.drop(1).toIntOrNull() ?: 1 })
}

internal class VideoLibrary(private val host: Activity, private val history: VideoHistory,
                            private val favorites: VideoFavorites) {
    fun bind(root: View, workspace: String, open: (String) -> Unit) {
        root.findViewById<View>(R.id.library_saved).setOnClickListener { Page(workspace,open).show(true) }
        root.findViewById<View>(R.id.library_history).setOnClickListener { Page(workspace,open).show(false) }
    }

    private inner class Page(val workspace: String, val open: (String) -> Unit) {
        val page = PlayerPage(host,"我的视频")
        val covers = LibraryCovers(host)
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16),dp(4),dp(16),0)
        }
        val tabs = host.layoutInflater.inflate(R.layout.library_tabs,body,false) as RadioGroup
        val status = page.text("",13f)
        val list = ListView(host).apply {
            divider = null
            dividerHeight = dp(10)
            isVerticalScrollBarEnabled = false
            setPadding(0,0,0,dp(24))
            clipToPadding = false
        }
        val empty = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        val saved get() = tabs.checkedRadioButtonId == R.id.saved_tab
        var rows = emptyList<LibraryItem>()
        val adapter = object : BaseAdapter() {
            override fun getCount() = rows.size
            override fun getItem(position: Int) = rows[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup) = row(rows[position])
        }
        fun dp(value: Int) = page.dp(value)

        fun show(initialSaved: Boolean) {
            body.addView(tabs)
            body.addView(status.apply { gravity=Gravity.CENTER_VERTICAL },MATCH_PARENT,dp(45))
            body.addView(FrameLayout(host).apply {
                addView(list,MATCH_PARENT,MATCH_PARENT)
                addView(empty,MATCH_PARENT,MATCH_PARENT)
            },LinearLayout.LayoutParams(MATCH_PARENT,0,1f))
            page.replaceBody(body)
            list.adapter = adapter
            list.emptyView = empty
            page.end.apply {
                text = "清空"
                setTextColor(UiColors.error)
                setOnClickListener {
                    AlertDialog.Builder(host).setTitle("清空播放历史？")
                        .setMessage("播放进度也会清除。收藏、问答、配音脚本和模型会保留。")
                        .setPositiveButton("清空") { _,_ -> history.clear(); refresh() }
                        .setNegativeButton("取消",null).show()
                }
            }
            tabs.setOnCheckedChangeListener { _,_ -> refresh(); list.setSelection(0) }
            tabs.check(if (initialSaved) R.id.saved_tab else R.id.history_tab)
            page.dialog.setOnDismissListener { covers.close() }
            page.show()
        }

        fun refresh() {
            rows = libraryItems(history.list(),if (saved) favorites.entries() else null)
            page.end.visibility = if (!saved && rows.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            status.text = if (rows.isEmpty()) "" else "${rows.size} 个视频    ·    在${workspace}中打开"
            empty.removeAllViews()
            if (rows.isEmpty()) {
                empty.addView(page.text(if (saved) "☆" else "▷",42f,if (saved) UiColors.warning else UiColors.accent))
                empty.addView(page.text(if (saved) "还没有收藏" else "还没有播放历史",19f,UiColors.ink).apply {
                    setPadding(0,dp(14),0,dp(6))
                })
                empty.addView(page.text(if (saved) "点视频标题旁的星标，两边都能找到。" else "同传打开过的视频会显示在这里。",14f))
            }
            adapter.notifyDataSetChanged()
        }

        fun row(item: LibraryItem): View {
            val record = item.history
            val starred = favorites.contains(item.link)
            val card = LinearLayout(host).apply {
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.button)
                setPadding(dp(10),dp(12),dp(2),dp(12))
                setOnClickListener {
                    page.dialog.dismiss()
                    open(if (saved) item.link else record?.input ?: item.link)
                }
            }
            val cover = ImageView(host).apply {
                val shade = when (item.link.hashCode() and 3) {
                    0 -> "#397C77"
                    1 -> "#63568C"
                    2 -> "#395F91"
                    else -> "#925F57"
                }
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor(shade),Color.parseColor("#16212E"))).apply {
                    cornerRadius = dp(10).toFloat()
                }
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setImageResource(R.drawable.library_play)
            }
            card.addView(cover,dp(86),dp(64))
            covers.load(cover,record?.cover.orEmpty())
            val info = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12),0,0,0)
                addView(page.text(item.name,15f,UiColors.ink).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTypeface(null,Typeface.BOLD)
                })
                val position = record?.let { history.position(it.bvid,it.cid) } ?: 0
                val detail = when {
                    position > 0 -> "上次看到 " + mediaTime(position)
                    record != null && record.time > 0 -> watchedAt(record.time)
                    else -> item.link.substringAfter("/video/").substringBefore('?')
                }
                addView(page.text(listOf(item.part,detail).filter { it.isNotEmpty() }.joinToString("  ·  "),12f,
                    if (position > 0) UiColors.accent else UiColors.muted).apply {
                    maxLines=1
                    ellipsize=TextUtils.TruncateAt.END
                    setPadding(0,dp(5),0,0)
                })
            }
            card.addView(info,LinearLayout.LayoutParams(0,WRAP_CONTENT,1f))
            card.addView(page.action(if (saved) "★" else "⋮").apply {
                textSize = if (saved) 21f else 25f
                setTextColor(if (saved || starred) UiColors.warning else UiColors.muted)
                contentDescription = if (saved) "取消收藏 ${item.name}" else "管理记录 ${item.name}"
                setOnClickListener { anchor ->
                    fun toggle() { favorites.toggle(item.link to item.title); refresh() }
                    if (saved) toggle() else PopupMenu(host,anchor).apply {
                        menu.add(if (starred) "取消收藏" else "加入收藏夹").setOnMenuItemClickListener { toggle(); true }
                        menu.add("删除这条记录").setOnMenuItemClickListener { history.remove(requireNotNull(record)); refresh(); true }
                        show()
                    }
                }
            },dp(48),dp(52))
            return card
        }
    }
}

private fun watchedAt(time: Long): String {
    val instant = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())
    val pattern = when (instant.toLocalDate()) {
        LocalDate.now() -> "今天 HH:mm"
        LocalDate.now().minusDays(1) -> "昨天 HH:mm"
        else -> "yyyy.MM.dd"
    }
    return DateTimeFormatter.ofPattern(pattern).format(instant)
}

// Covers only use existing history metadata. Keep decoded thumbnails for this dialog's lifetime.
private class LibraryCovers(private val host: Activity) {
    private val pool = Executors.newFixedThreadPool(2)
    private val images = mutableMapOf<String,Bitmap?>()
    private val waiting = mutableMapOf<String,MutableList<java.lang.ref.WeakReference<ImageView>>>()
    private var closed = false
    fun close() { closed=true; pool.shutdownNow(); waiting.clear(); images.clear() }
    private fun display(view: ImageView, bitmap: Bitmap) {
        view.scaleType = ImageView.ScaleType.CENTER_CROP
        view.setImageBitmap(bitmap)
    }
    fun load(view: ImageView, source: String) {
        val url = source.replaceFirst("http://","https://")
        if (closed || !Regex("""https://i[0-9]+\.hdslb\.com/[A-Za-z0-9/_-]+\.(jpg|jpeg|png|webp)""").matches(url)) return
        if (url in images) { images[url]?.let { display(view,it) }; return }
        val targets = waiting.getOrPut(url) { mutableListOf() }
        targets.add(java.lang.ref.WeakReference(view))
        if (targets.size > 1) return
        pool.execute {
            val bitmap = runCatching {
                val c = URL("$url@240w_160h_1c.webp").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout=4000
                    c.readTimeout=5000
                    c.instanceFollowRedirects=false
                    c.inputStream.use { BitmapFactory.decodeStream(it) }
                } finally { c.disconnect() }
            }.getOrNull()
            host.runOnUiThread {
                if (!closed) {
                    images[url] = bitmap
                    waiting.remove(url)?.forEach { ref -> if (bitmap != null) ref.get()?.let { display(it,bitmap) } }
                }
            }
        }
    }
}

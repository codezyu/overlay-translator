package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.Toast

// Use the resolved part even when the original input was a short link or share text.
internal fun favoriteLink(clip: Clip, input: String): String {
    val page = Regex("""^P(\d+) · """).find(clip.title)?.groupValues?.get(1)?.toIntOrNull()
        ?: Regex("""[?&]p=(\d+)""").find(input)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    return "https://www.bilibili.com/video/${clip.id}" + if (page > 1) "?p=$page" else ""
}

// One activity owns both buttons. Only the URL and title enter storage.
internal class VideoFavorites(private val host: Activity) {
    private val prefs = host.getSharedPreferences("video-favorites",Activity.MODE_PRIVATE)
    private val stars = mutableMapOf<Button,Pair<String,String>>()

    fun bind(button: Button, clip: Clip?, input: String) {
        if (clip == null) {
            stars.remove(button)
            button.visibility = View.GONE
            return
        }
        val item = favoriteLink(clip,input) to clip.title
        if (stars[button] == item) return
        stars[button] = item
        button.visibility = View.VISIBLE
        button.setOnClickListener { toggle(item) }
        refresh()
    }

    private fun refresh() {
        stars.forEach { (button,item) ->
            val saved = prefs.contains(item.first)
            button.text = if (saved) "★" else "☆"
            button.contentDescription = if (saved) "取消收藏视频" else "收藏视频"
            button.setTextColor(Color.parseColor(if (saved) "#FFD373" else "#B4C5DB"))
        }
    }

    private fun toggle(item: Pair<String,String>) {
        val saved = prefs.contains(item.first)
        if (saved) prefs.edit().remove(item.first).apply()
        else prefs.edit().putString(item.first,item.second).apply()
        refresh()
        Toast.makeText(host,if (saved) "已取消收藏" else "已收藏到视频收藏夹",Toast.LENGTH_SHORT).show()
    }

    fun show(open: (String) -> Unit) {
        val entries = prefs.all.mapNotNull { (link,title) -> (title as? String)?.let { link to it } }
            .sortedBy { it.second }
        val dialog = AlertDialog.Builder(host).setTitle("视频收藏夹").setNegativeButton("关闭",null)
        if (entries.isEmpty()) dialog.setMessage("打开视频后，点标题旁的 ☆ 收藏。同传和问答共用，只保存视频链接和标题。")
        else dialog.setItems(entries.map { it.second }.toTypedArray()) { _,index -> open(entries[index].first) }
            .setNeutralButton("取消收藏") { _,_ ->
                AlertDialog.Builder(host).setTitle("选择要取消收藏的视频")
                    .setItems(entries.map { it.second }.toTypedArray()) { _,index ->
                        val item = entries[index]
                        if (prefs.contains(item.first)) toggle(item)
                        show(open)
                    }.setNegativeButton("返回") { _,_ -> show(open) }.show()
            }
        dialog.show()
    }
}

package app.interpreter.bili

import android.app.Activity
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

    fun toggle(item: Pair<String,String>) {
        val saved = prefs.contains(item.first)
        if (saved) prefs.edit().remove(item.first).apply()
        else prefs.edit().putString(item.first,item.second).apply()
        refresh()
        Toast.makeText(host,if (saved) "已取消收藏" else "已收藏到视频收藏夹",Toast.LENGTH_SHORT).show()
    }

    fun contains(link: String) = prefs.contains(link)

    fun entries() = prefs.all.mapNotNull { (link,title) -> (title as? String)?.let { link to it } }
}

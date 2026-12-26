package app.interpreter.bili

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView

/** Keeps playback controls available while switching between listening, sources and settings. */
internal class ListeningLayout(
    private val host: Activity, private val history: VideoHistory, private val open: (String) -> Unit
) {
    private fun view(id: Int) = host.findViewById<View>(id)
    private fun button(id: Int) = host.findViewById<Button>(id)
    private val scroll = host.findViewById<ScrollView>(R.id.listening_scroll)
    private val settings = view(R.id.controls)
    private val source = view(R.id.source_panel)
    private val change = button(R.id.change_source)
    private val configure = button(R.id.toggle_settings)
    private val picture = button(R.id.toggle_picture)
    private val frame = view(R.id.picture_frame)
    private val prefs = host.getSharedPreferences("history",Context.MODE_PRIVATE)
    private val refresh = SharedPreferences.OnSharedPreferenceChangeListener { _,key ->
        if (key == "entries" && source.visibility == View.VISIBLE) recent()
    }
    private var playingPage = false
    private var expanded = false
    private var login = false
    private var retry = false

    init {
        change.setOnClickListener { panels(false,source.visibility != View.VISIBLE) }
        configure.setOnClickListener { panels(settings.visibility != View.VISIBLE,false) }
        picture.setOnClickListener {
            expanded = !expanded
            panels(false,false)
        }
        scroll.addOnLayoutChangeListener { _,_,top,_,bottom,_,oldTop,_,oldBottom ->
            if (bottom-top != oldBottom-oldTop) fitText()
        }
        prefs.registerOnSharedPreferenceChangeListener(refresh)
        media(false,false)
    }

    fun close() = prefs.unregisterOnSharedPreferenceChangeListener(refresh)

    private fun recent() {
        val list = host.findViewById<LinearLayout>(R.id.recent_items)
        list.removeAllViews()
        val items = libraryItems(history.list(),null).take(3)
        view(R.id.recent_section).visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        for (item in items) {
            val entry = item.history ?: continue
            val ms = history.position(entry.bvid,entry.cid)
            val progress = if (ms > 0) " · " + mediaTime(ms) else ""
            list.addView(Button(host,null,0,R.style.Action_Row).apply {
                text = listOf(item.part + progress,item.name).filter { it.isNotBlank() }.joinToString("　")
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setOnClickListener { open(item.link) }
            },LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT)
        }
    }

    fun media(visible: Boolean, signingIn: Boolean) {
        playingPage = visible && !signingIn
        login = signingIn
        retry = false
        view(R.id.listening_tools).visibility = if (login) View.GONE else View.VISIBLE
        view(R.id.listening_body).visibility = if (playingPage) View.VISIBLE else View.GONE
        picture.visibility = if (playingPage) View.VISIBLE else View.GONE
        panels(false,false)
    }

    fun offerRetry() {
        retry = true
        if (source.visibility != View.VISIBLE) change.text = "打开重试"
    }

    fun showPicture() {
        if (playingPage && !expanded) {
            expanded = true
            panels(false,false)
        }
    }

    fun back(): Boolean {
        if (settings.visibility != View.VISIBLE && !(playingPage && source.visibility == View.VISIBLE)) return false
        panels(false,false)
        return true
    }

    private fun panels(options: Boolean, swap: Boolean) {
        val showSource = !login && !options && (!playingPage || swap)
        if (!showSource) view(R.id.link).clearFocus()
        settings.visibility = if (options) View.VISIBLE else View.GONE
        source.visibility = if (showSource) View.VISIBLE else View.GONE
        if (showSource) recent()
        change.visibility = if (playingPage && !options) View.VISIBLE else View.GONE
        change.text = if (showSource) "收起" else if (retry) "打开重试" else "换内容"
        configure.text = if (options) "收起设置" else "设置"
        picture.text = if (expanded) "收起画面" else "看画面"
        // Keep the same WebView and video clock when the user folds the picture.
        val show = login || expanded
        frame.layoutParams = frame.layoutParams.apply { height = if (show) LayoutParams.WRAP_CONTENT else 0 }
        frame.importantForAccessibility = if (show) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        fitText()
        scroll.scrollTo(0,0)
    }

    private fun fitText() {
        if (scroll.height <= 0) return
        val density = host.resources.displayMetrics.density
        val target = (scroll.height - density * (if (expanded) 380 else 250))
            .coerceIn(170f*density,440f*density).toInt()
        val text = view(R.id.subtitle_scroll)
        if (text.layoutParams.height != target) text.layoutParams = text.layoutParams.apply { height = target }
    }
}

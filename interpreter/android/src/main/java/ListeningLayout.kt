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
    private val source = view(R.id.source_panel)
    private val change = button(R.id.change_source)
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
        change.setOnClickListener { panels(source.visibility != View.VISIBLE) }
        picture.setOnClickListener {
            expanded = !expanded
            panels(false)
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
        val ui = QuestionViews(host)
        if (items.isEmpty()) list.addView(ui.label("打开视频后，可以从这里继续收听。",14,UiColors.muted))
        for (item in items) {
            val entry = item.history ?: continue
            val ms = history.position(entry.bvid,entry.cid)
            val detail = listOf(item.part,if (ms > 0) "上次听到 " + mediaTime(ms) else "从头收听")
                .filter { it.isNotBlank() }.joinToString(" · ")
            list.addView(LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                background = ui.card(UiColors.panel)
                setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
                addView(ui.label(item.name,16).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                addView(ui.label(detail,13,UiColors.muted).apply { setPadding(0,ui.dp(5),0,0) })
                setOnClickListener { open(item.link) }
            },LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = ui.dp(8)
            })
        }
    }

    fun media(visible: Boolean, signingIn: Boolean) {
        playingPage = visible && !signingIn
        login = signingIn
        retry = false
        view(R.id.listening_tools).visibility = if (playingPage) View.VISIBLE else View.GONE
        view(R.id.listening_body).visibility = if (playingPage) View.VISIBLE else View.GONE
        picture.visibility = if (playingPage) View.VISIBLE else View.GONE
        panels(false)
    }

    fun offerRetry() {
        retry = true
        if (source.visibility != View.VISIBLE) change.text = "打开重试"
    }

    fun showPicture() {
        if (playingPage && !expanded) {
            expanded = true
            panels(false)
        }
    }

    fun back(): Boolean {
        if (!playingPage || source.visibility != View.VISIBLE) return false
        panels(false)
        return true
    }

    private fun panels(swap: Boolean) {
        val showSource = !login && (!playingPage || swap)
        if (!showSource) view(R.id.link).clearFocus()
        source.visibility = if (showSource) View.VISIBLE else View.GONE
        if (showSource) recent()
        change.visibility = if (playingPage) View.VISIBLE else View.GONE
        change.text = if (showSource) "收起" else if (retry) "打开重试" else "换内容"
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

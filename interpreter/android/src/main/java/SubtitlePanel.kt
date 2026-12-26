package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.*
import android.widget.*

class SubtitlePanel(private val host:Activity, private val multiSpeaker:MultiSpeakerEngine,
                    private val currentTrack:()->Track?) {
    private val subtitleScroll = host.findViewById<ScrollView>(R.id.subtitle_scroll)
    private val subtitleList = host.findViewById<LinearLayout>(R.id.subtitle_list)
    private var subtitleTrack: Track? = null
    private var subtitleFirst = 0
    private var subtitleFocus = -1
    private var owners = IntArray(0)
    var displaySpeakers: IntArray? = null
    private val subtitleRows = mutableListOf<TextView>()
    private var scrollTarget: Pair<Int, Boolean>? = null
    private val subtitlePreDraw = ViewTreeObserver.OnPreDrawListener {
        val pending = scrollTarget
        scrollTarget = null
        if (pending != null) {
            val row = subtitleList.getChildAt(pending.first)
            if (row != null && row.parent === subtitleList) {
                val maxScroll = (subtitleList.height - subtitleScroll.height).coerceAtLeast(0)
                val target = (row.top + (row.height - subtitleScroll.height).coerceAtMost(0) / 2).coerceIn(0, maxScroll)
                if (pending.second) subtitleScroll.smoothScrollTo(0, target) else subtitleScroll.scrollTo(0, target)
            }
        }
        true
    }

    init { subtitleScroll.viewTreeObserver.addOnPreDrawListener(subtitlePreDraw) }
    fun close() {
        subtitleScroll.viewTreeObserver.removeOnPreDrawListener(subtitlePreDraw)
        clearSubtitles()
    }

    fun clearSubtitles() {
        subtitleTrack = null
        displaySpeakers = null
        subtitleFirst = 0
        subtitleFocus = -1
        scrollTarget = null
        subtitleRows.clear()
        subtitleList.removeAllViews()
        subtitleScroll.visibility = View.GONE
    }

    fun refreshMarks() {
        val t = subtitleTrack ?: return
        if (t !== currentTrack() || subtitleRows.isEmpty()) return
        val old = owners
        owners = IntArray(subtitleRows.size)
        var through = -1
        for (pos in subtitleRows.indices) {
            val i = subtitleFirst + pos
            val group = subtitleList.getChildAt(pos)
            if (i <= through) {
                owners[pos] = owners[pos-1]
                group.visibility = View.GONE
                continue
            }
            group.visibility = View.VISIBLE
            owners[pos] = pos
            val marked = multiSpeaker.marked(t,i)
            var end = minOf(t.sentenceEnd(i,displaySpeakers),subtitleFirst+subtitleRows.lastIndex)
            for (n in i+1..end) if (multiSpeaker.marked(t,n) != marked) { end = n-1; break }
            through = end
            val text = (i..end).joinToString("") { t.lines[it] }.ifBlank { "…" }
            if (subtitleRows[pos].text.toString() != text) subtitleRows[pos].text = text
            val button = (subtitleList.getChildAt(pos) as LinearLayout).getChildAt(1) as TextView
            val id = multiSpeaker.speakerAt(i)
            button.visibility = if (id >= 0 && multiSpeaker.config.max > 1) View.VISIBLE else View.GONE
            if (button.visibility != View.VISIBLE) continue
            val label = multiSpeaker.speakerLabel(id)
            val styleKey = Triple(id,marked,label to end)
            if (button.tag == styleKey) continue
            button.tag = styleKey
            button.background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 12f * host.resources.displayMetrics.density
                setColor(if (marked) UiColors.selected else UiColors.control)
            }
            button.text = label.take(6) + "\n" + if (marked) "↶ 撤销" else "错了"
            button.contentDescription = if (marked) "撤销角色纠正，$label" else "说话人不是$label，纠正角色"
            button.setTextColor(if (marked) UiColors.accent else UiColors.muted)
            button.setOnClickListener {
                val choices = multiSpeaker.alternatives(id)
                when {
                    marked -> multiSpeaker.correct(t,i,end,id,null)
                    choices.size == 1 -> multiSpeaker.correct(t,i,end,id,choices.single())
                    choices.isNotEmpty() -> AlertDialog.Builder(host).setTitle("这句话是谁说的？")
                        .setItems(choices.map { "${it+1} · ${multiSpeaker.speakerLabel(it)}" }.toTypedArray()) { _,n ->
                            multiSpeaker.correct(t,i,end,id,choices[n])
                        }.setNegativeButton("取消",null).show()
                    else -> Toast.makeText(host,"请先在音色与角色中设置其他角色",Toast.LENGTH_SHORT).show()
                }
            }
        }
        if (!owners.contentEquals(old)) {
            applySubtitleHighlight()
            requestSubtitleScroll(subtitleFocus,false)
        }
    }

    private fun applySubtitleHighlight() {
        for ((pos, row) in subtitleRows.withIndex()) {
            val on = owners.getOrNull(subtitleFocus-subtitleFirst) == pos
            val size = if (on) 21f else 16f
            if (row.tag != size) {
                row.tag = size
                row.textSize = size
            }
            row.setTextColor(if (on) UiColors.accent else UiColors.muted)
            row.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun requestSubtitleScroll(highlight: Int, smooth: Boolean) {
        val pos = highlight - subtitleFirst
        if (highlight < 0 || pos !in subtitleRows.indices) {
            scrollTarget = null
            return
        }
        scrollTarget = (owners.getOrNull(pos) ?: pos) to smooth
        subtitleScroll.invalidate()
    }

    // 只渲染当前朗读行附近的一段字幕；行号没变时不重建、不重绘。
    fun updateSubtitles(track: Track, activeLine: Int) {
        val count = track.lines.size
        if (count == 0) {
            if (subtitleTrack !== track) {
                clearSubtitles()
                subtitleTrack = track
            }
            return
        }
        val highlight = if (activeLine in 0 until count) activeLine else subtitleFocus
        val focus = if (highlight >= 0) highlight else 0
        val rebuild = subtitleTrack !== track || subtitleRows.isEmpty() ||
            focus < subtitleFirst || focus >= subtitleFirst + subtitleRows.size
        if (rebuild) {
            val range = subtitleWindow(focus, count)
            subtitleTrack = track
            subtitleFirst = range.first
            subtitleRows.clear()
            subtitleList.removeAllViews()
            val pad = (6 * host.resources.displayMetrics.density).toInt()
            for (idx in range) {
                val row = TextView(host).apply {
                    text = track.lines[idx].ifBlank { "…" }
                    textSize = 16f
                    setLineSpacing(0f, 1.25f)
                    setPadding(0, pad, 0, pad)
                }
                val group = LinearLayout(host).apply { gravity = Gravity.CENTER_VERTICAL }
                group.addView(row,LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1f))
                val mark = TextView(host).apply {
                    gravity = Gravity.CENTER
                    textSize = 12f
                    minHeight = pad*8
                    setPadding(0,0,0,0)
                    isFocusable = true
                    setBackgroundResource(android.R.drawable.list_selector_background)
                }
                group.addView(mark,LinearLayout.LayoutParams(pad*12,LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(pad,pad/2,0,pad/2) })
                subtitleList.addView(group, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                subtitleRows.add(row)
            }
            subtitleFocus = highlight
            refreshMarks()
            applySubtitleHighlight()
            subtitleScroll.visibility = View.VISIBLE
            requestSubtitleScroll(highlight, smooth = false)
        } else if (highlight != subtitleFocus) {
            subtitleFocus = highlight
            applySubtitleHighlight()
            requestSubtitleScroll(highlight, smooth = true)
        }
    }
}

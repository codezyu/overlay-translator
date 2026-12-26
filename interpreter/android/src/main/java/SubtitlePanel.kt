package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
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
    private val hints = host.getSharedPreferences("subtitle-hints",0)
    private var hinted = hints.getBoolean("speaker",false)
    private var correction: AlertDialog? = null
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
        correction?.dismiss()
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
            val id = multiSpeaker.speakerAt(i)
            for (n in i+1..end) {
                if (multiSpeaker.marked(t,n) != marked || multiSpeaker.speakerAt(n) != id) {
                    end = n-1
                    break
                }
            }
            through = end
            val text = (i..end).joinToString("") { t.lines[it] }.ifBlank { "…" }
            val row = subtitleRows[pos]
            if (id < 0 || multiSpeaker.config.max <= 1) {
                if (row.movementMethod != null) {
                    row.movementMethod = null
                    row.setOnLongClickListener(null)
                    row.isLongClickable = false
                    row.isClickable = false
                }
                if (row.text.toString() != text) row.text = text
                continue
            }
            val label = multiSpeaker.speakerLabel(id)
            val prefix = "$label："
            val value = prefix + text
            if (row.text.toString() == value && row.movementMethod != null && row.tag == SpeakerTag(id,end,marked)) continue
            row.tag = SpeakerTag(id,end,marked)
            fun select() = chooseSpeaker(t,i,end,id,label,marked)
            val name = object : ClickableSpan() {
                override fun updateDrawState(ds: TextPaint) {
                    ds.color = UiColors.accent
                    ds.isUnderlineText = false
                    ds.isFakeBoldText = true
                }
                override fun onClick(widget: View) = select()
            }
            row.movementMethod = LinkMovementMethod.getInstance()
            row.text = SpannableString(value).apply {
                setSpan(name,0,prefix.length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            row.setOnLongClickListener { select(); true }
            if (!hinted) row.post {
                if (!hinted && row.isShown && row.movementMethod != null && row.getGlobalVisibleRect(android.graphics.Rect())) {
                    hinted = true
                    hints.edit().putBoolean("speaker",true).apply()
                    Toast.makeText(host,"说话人不对？点名字或长按字幕即可更换",Toast.LENGTH_LONG).show()
                }
            }
        }
        if (!owners.contentEquals(old)) {
            applySubtitleHighlight()
            requestSubtitleScroll(subtitleFocus,false)
        }
    }

    private data class SpeakerTag(val id: Int, val end: Int, val marked: Boolean)

    private fun chooseSpeaker(t: Track, start: Int, end: Int, id: Int, label: String, marked: Boolean) {
        if (correction?.isShowing == true || t !== currentTrack()) return
        val choices = multiSpeaker.alternatives(id)
        val names = choices.map(multiSpeaker::speakerLabel).toMutableList()
        if (marked) names.add("恢复自动识别")
        if (names.isEmpty()) {
            Toast.makeText(host,"请先在音色与角色中设置其他角色",Toast.LENGTH_SHORT).show()
            return
        }
        correction = AlertDialog.Builder(host).setTitle("这句话是谁说的？\n当前 · $label")
            .setItems(names.toTypedArray()) { _,index ->
                if (t === currentTrack()) multiSpeaker.correct(t,start,end,id,choices.getOrNull(index))
            }.setNegativeButton("取消",null).show()
    }

    private fun applySubtitleHighlight() {
        for ((pos, row) in subtitleRows.withIndex()) {
            val on = owners.getOrNull(subtitleFocus-subtitleFirst) == pos
            val size = if (on) 21f else 16f
            row.textSize = size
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
                subtitleList.addView(row,LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT))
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

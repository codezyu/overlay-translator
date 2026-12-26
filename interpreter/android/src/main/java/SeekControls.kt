package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

// AbsSeekBar also calls onStopTrackingTouch on ACTION_CANCEL, for example
// when switching apps mid-drag. Never mistake that event for a release.
class VideoSeekBar(context: Context, attrs: AttributeSet?) : SeekBar(context,attrs) {
    internal var cancelled = false
        private set
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL
        return super.dispatchTouchEvent(event)
    }
}

internal class SeekControls(private val host: Activity, private val jump: (Long) -> Unit) {
    private val bar = host.findViewById<VideoSeekBar>(R.id.video_seek)
    private val label = host.findViewById<TextView>(R.id.playback)
    private val target = host.findViewById<View>(R.id.jump_time)
    private val hint = host.findViewById<View>(R.id.jump_hint)
    private val back = host.findViewById<View>(R.id.skip_back)
    private val forward = host.findViewById<View>(R.id.skip_forward)
    private val preview = SeekPreview()
    private var duration = 0L
    private var position = 0L
    private var status = ""
    private var dialog: AlertDialog? = null

    init {
        back.setOnClickListener { request((position-15000L).coerceAtLeast(0L)) }
        forward.setOnClickListener { request((position+15000L).coerceAtMost(duration-1)) }
        target.setOnClickListener { if (duration > 0) open() }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(s: SeekBar) { preview.begin(s.progress) }
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || duration <= 0) return
                if (preview.dragging) {
                    preview.move(progress)
                    label.text = host.getString(R.string.jump_preview,mediaTime(progress*1000L))
                    hint.visibility = View.GONE
                } else {
                    // Keyboard and TalkBack changes have no drag lifecycle.
                    request(progress*1000L)
                }
            }
            override fun onStopTrackingTouch(s: SeekBar) {
                val ms = preview.finish(bar.cancelled,duration)
                if (ms != null) request(ms) else render()
            }
        })
        reset()
    }

    fun reset() {
        dialog?.dismiss()
        duration = 0
        position = 0
        preview.finish(true,0)
        back.alpha = 0.3f
        forward.alpha = 0.3f
        back.isEnabled = false
        forward.isEnabled = false
        bar.isEnabled = false
        target.isEnabled = false
        target.contentDescription = null
        hint.visibility = View.GONE
        bar.progress = 0
    }

    fun update(ms: Long, length: Long, value: String) {
        position = ms
        duration = length
        status = value
        if (!preview.dragging) render()
    }

    private fun render() {
        val available = duration > 0
        back.isEnabled = available && position > 0
        forward.isEnabled = available && position < duration-1
        back.alpha = if (back.isEnabled) 1f else 0.3f
        forward.alpha = if (forward.isEnabled) 1f else 0.3f
        bar.isEnabled = available
        target.isEnabled = available
        val max = lastSeekSecond(duration)
        if (bar.max != max) {
            bar.max = max
            bar.keyProgressIncrement = 1
        }
        val second = (position/1000).coerceIn(0L,max.toLong()).toInt()
        if (bar.progress != second) bar.progress = second
        if (label.text != status) label.text = status
        val description = if (available) host.getString(R.string.jump_label,status) else null
        if (description != target.contentDescription) target.contentDescription = description
        if (Build.VERSION.SDK_INT >= 30 && bar.stateDescription != status) bar.stateDescription = status
        hint.visibility = if (available) View.VISIBLE else View.GONE
    }

    private fun request(ms: Long) {
        if (ms !in 0 until duration) return
        update(ms,duration,host.getString(R.string.jump_target,mediaTime(ms)))
        jump(ms)
    }

    private fun open() {
        if (dialog != null) return
        fun dp(n: Int) = (n*host.resources.displayMetrics.density+0.5f).toInt()
        val content = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24),dp(12),dp(24),0)
        }
        val info = TextView(host).apply {
            text = host.getString(R.string.jump_length,mediaTime(position),mediaTime(duration))
            textSize = 14f
            setTextColor(UiColors.muted)
        }
        content.addView(info)
        val row = LinearLayout(host).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0,dp(10),0,dp(8))
        }
        val field = EditText(host).apply {
            id = R.id.seek_input
            isSaveEnabled = false
            hint = "12:34 或 1:02:03"
            contentDescription = "跳转时间"
            textSize = 22f
            setSingleLine()
            setRawInputType(InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME)
            imeOptions = EditorInfo.IME_ACTION_GO
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        row.addView(field,LinearLayout.LayoutParams(0,dp(56),1f))
        // Some numeric keyboards omit the separator.
        row.addView(Button(host,null,0,R.style.Action).apply {
            text = "："
            contentDescription = "插入冒号"
            textSize = 23f
            setOnClickListener {
                val start = field.selectionStart.coerceAtLeast(0)
                val end = field.selectionEnd.coerceAtLeast(0)
                field.text.replace(minOf(start,end),maxOf(start,end),":")
                field.requestFocus()
            }
        },dp(52),dp(50))
        content.addView(row)
        val feedback = TextView(host).apply { textSize=14f }
        content.addView(feedback)
        val box = AlertDialog.Builder(host).setTitle("跳转到时间点").setView(content)
            .setNegativeButton("取消",null).setPositiveButton("跳转",null).create()
        dialog = box
        box.setOnDismissListener { dialog = null }
        box.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        box.show()
        val ok = box.getButton(AlertDialog.BUTTON_POSITIVE)
        fun checkInput(): Long? {
            val ms = parseSeekTime(field.text.toString())
            val valid = ms != null && ms in 0 until duration
            ok.isEnabled = valid
            feedback.setTextColor(if (valid) UiColors.accent else if (field.text.isBlank()) UiColors.muted else UiColors.warning)
            feedback.text = when {
                field.text.isBlank() -> "可输入分:秒、时:分:秒，或直接输入总秒数"
                ms == null -> "请检查格式。秒数和小时后的分钟数都要小于 60"
                !valid -> host.getString(R.string.jump_range,mediaTime(duration))
                else -> host.getString(R.string.jump_target,mediaTime(ms))
            }
            return ms.takeIf { valid }
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { checkInput() }
        })
        ok.setOnClickListener { checkInput()?.let { box.dismiss(); request(it) } }
        field.setOnEditorActionListener { _,action,_ ->
            if (action == EditorInfo.IME_ACTION_GO) {
                if (ok.isEnabled) ok.performClick()
                true
            } else false
        }
        checkInput()
        field.requestFocus()
    }
}

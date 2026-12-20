package app.interpreter.bili

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText

internal fun bindVideoLink(input: EditText, clear: View, submit: Button, changed: () -> Unit) {
    val padding = input.paddingEnd
    clear.setOnClickListener {
        input.text.clear()
        input.requestFocus()
        input.context.getSystemService(InputMethodManager::class.java)
            .showSoftInput(input,InputMethodManager.SHOW_IMPLICIT)
    }
    input.addTextChangedListener(object: TextWatcher {
        private var pasted: String? = null
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            pasted = s?.let { replacementLink(it,start,count) }
        }
        override fun afterTextChanged(s: Editable?) {
            val link = pasted
            if (link != null && s != null) {
                pasted = null
                s.replace(0,s.length,link)
                input.setSelection(s.length)
                return
            }
            val empty = s.isNullOrEmpty()
            clear.visibility = if (empty) View.GONE else View.VISIBLE
            val end = if (empty) padding else clear.layoutParams.width
            if (end != input.paddingEnd)
                input.setPaddingRelative(input.paddingStart,input.paddingTop,end,input.paddingBottom)
            changed()
        }
    })
    input.setOnEditorActionListener { _,action,_ ->
        if (action == EditorInfo.IME_ACTION_GO) {
            if (submit.isEnabled) submit.performClick()
            true
        } else false
    }
}

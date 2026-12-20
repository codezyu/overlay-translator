package app.interpreter.bili

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewStub
import android.view.inputmethod.InputMethodManager
import android.widget.RadioGroup

/** Switch visible workspaces without starting, pausing or resetting the other one. */
internal class ToolTabs(
    private val host: Activity, private val create: (View) -> QuestionPage,
    private val interpreterReady: () -> Unit
) {
    private val prefs = host.getSharedPreferences("tool-tabs",Context.MODE_PRIVATE)
    private val buttons = host.findViewById<RadioGroup>(R.id.workspace)
    private val player = host.findViewById<View>(R.id.screen)
    private var questions: QuestionPage? = null
    private var initialized = false
    private var resumed = false
    val asking get() = buttons.checkedRadioButtonId == R.id.tab_questions

    init {
        buttons.setOnCheckedChangeListener { _,checked ->
            val selected = checked == R.id.tab_questions
            host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(player.windowToken,0)
            host.findViewById<View>(R.id.home).requestFocus()
            player.visibility = if (selected) View.INVISIBLE else View.VISIBLE
            if (selected && questions == null) {
                questions = create(host.findViewById<ViewStub>(R.id.question_stub).inflate())
                if (resumed) questions?.resume()
            }
            if (!selected && !initialized) {
                initialized = true
                interpreterReady()
            }
            questions?.show(selected)
            prefs.edit().putBoolean("questions",selected).apply()
        }
        buttons.check(if (host.intent.action == OPEN_QUESTIONS || prefs.getBoolean("questions",false))
            R.id.tab_questions else R.id.tab_interpret)
    }

    fun receive(text: String): Boolean {
        if (!asking) return false
        questions?.open(text)
        return true
    }
    fun destination(session: String, turn: Int) {
        buttons.check(R.id.tab_questions)
        questions?.destination(session,turn)
    }
    fun refresh() { questions?.refresh() }
    fun back() = asking && questions?.back() == true
    fun resume() { resumed=true; questions?.resume() }
    fun pause() { resumed=false; questions?.pause() }
    fun trim() { questions?.trim() }
    fun close() { questions?.close() }
}

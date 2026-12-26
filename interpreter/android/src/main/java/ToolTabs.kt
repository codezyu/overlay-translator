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
    private val createBooks: (View)->BookPage,
    private val interpreterReady: () -> Unit
) {
    private val prefs = host.getSharedPreferences("tool-tabs",Context.MODE_PRIVATE)
    private val buttons = host.findViewById<RadioGroup>(R.id.workspace)
    private val player = host.findViewById<View>(R.id.screen)
    private val settings = host.findViewById<android.widget.ScrollView>(R.id.app_settings)
    private val toggle = host.findViewById<android.widget.Button>(R.id.toggle_settings)
    private var books: BookPage? = null
    private var questions: QuestionPage? = null
    private var initialized = false
    private var resumed = false
    val asking get() = buttons.checkedRadioButtonId == R.id.tab_questions

    init {
        toggle.setOnClickListener {
            if (!closeSettings()) {
                host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(player.windowToken,0)
                host.findViewById<View>(R.id.home).requestFocus()
                settings.visibility = View.VISIBLE
                settings.scrollTo(0,0)
                toggle.text = "返回"
            }
        }
        buttons.setOnCheckedChangeListener { _,checked ->
            closeSettings()
            val selected = checked == R.id.tab_questions
            val reading = checked == R.id.tab_books
            val scroller = host.findViewById<android.widget.HorizontalScrollView>(R.id.tab_scroll)
            scroller.post {
                val button = buttons.findViewById<View>(checked) ?: return@post
                scroller.smoothScrollTo(button.left-(scroller.width-button.width)/2,0)
            }
            host.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(player.windowToken,0)
            host.findViewById<View>(R.id.home).requestFocus()
            player.visibility = if (selected || reading) View.INVISIBLE else View.VISIBLE
            if (selected && questions == null) {
                questions = create(host.findViewById<ViewStub>(R.id.question_stub).inflate())
                if (resumed) questions?.resume()
            }
            if (reading && books==null) books=createBooks(host.findViewById<ViewStub>(R.id.book_stub).inflate())
            books?.show(reading)
            if (!selected && !reading && !initialized) {
                initialized = true
                interpreterReady()
            }
            questions?.show(selected)
            prefs.edit().putBoolean("questions",selected).putBoolean("books",reading).apply()
        }
        buttons.check(when {
            host.intent.action==OPEN_BOOKS -> R.id.tab_books
            host.intent.action==OPEN_QUESTIONS -> R.id.tab_questions
            prefs.getBoolean("books",false) -> R.id.tab_books
            prefs.getBoolean("questions",false) -> R.id.tab_questions
            else -> R.id.tab_interpret
        })
    }

    fun closeSettings(): Boolean {
        if (settings.visibility != View.VISIBLE) return false
        settings.visibility = View.GONE
        toggle.text = "设置"
        return true
    }

    fun modelSettings() {
        if (asking) questions?.setup()
        else host.questionSettings((host.application as InterpreterApplication).questions.settings,
            { host.findViewById<View>(R.id.service_settings).performClick() }) { books?.render() }
    }

    fun book(link:String="",emphasis:String="") {
        closeSettings()
        buttons.check(R.id.tab_books)
        if (link.isNotBlank()) books?.receive(link,emphasis)
    }

    fun receive(text: String): Boolean {
        closeSettings()
        if (buttons.checkedRadioButtonId==R.id.tab_books) { book(text); return true }
        if (!asking) return false
        questions?.open(text)
        return true
    }
    fun destination(session: String, turn: Int) {
        closeSettings()
        buttons.check(R.id.tab_questions)
        questions?.destination(session,turn)
    }
    fun refresh() { questions?.refresh() }
    fun back() = asking && questions?.back() == true
    fun resume() { resumed=true; questions?.resume() }
    fun pause() { resumed=false; questions?.pause() }
    fun trim() { questions?.trim() }
    fun close() { questions?.close(); books?.close() }
}

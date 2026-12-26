package app.interpreter.bili

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

private fun Context.voicePrefs() = getSharedPreferences("narration", Context.MODE_PRIVATE)

fun Context.savedVoice(): VoiceChoice = voicePrefs().let {
    VoiceChoice(it.getString("engine", null), it.getString("voice", null))
}

// The book service is lazy and may start only after the video settings have migrated.
internal fun Context.preserveBookVoice() {
    val books = getSharedPreferences("book-reader",0)
    if (books.getBoolean("chosen",false)) return
    val old = savedVoice()
    books.edit().putBoolean("chosen",true).putString("engine",old.engine).putString("name",old.name).apply()
}

fun Context.saveVoice(choice: VoiceChoice) {
    voicePrefs().edit().putString("engine", choice.engine).putString("voice", choice.name).apply()
}

fun Context.speechEngines(): Map<String, String> {
    val pm = packageManager
    return pm.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0)
        .associate { it.serviceInfo.packageName to it.loadLabel(pm).toString() }
}

// A picker owns its candidate connection until Save transfers it to Narrator.
class ChineseSpeech(context: Context, val packageName: String?, loaded: (ChineseSpeech, Boolean) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var defaultLanguage: Locale? = null
    var options: List<Voice> = emptyList()
        private set
    val engine = TextToSpeech(context.applicationContext, { result ->
        main.post {
            if (!closed) loaded(this, result == TextToSpeech.SUCCESS && enumerate())
        }
    }, packageName)

    private fun enumerate(): Boolean {
        options = engine.voices.orEmpty().filter {
            isChineseVoice(it.locale.language) &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
        }.sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.locale.toLanguageTag() }, { it.name }))
        defaultLanguage = listOf(Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE, Locale.CHINESE)
            .firstOrNull { engine.isLanguageAvailable(it) >= 0 }
        return defaultLanguage != null || options.isNotEmpty()
    }

    fun select(name: String?): Boolean {
        if (closed) return false
        if (name == null) {
            defaultLanguage?.let { if (engine.setLanguage(it) >= 0) return true }
        }
        val voice = if (name == null) options.firstOrNull() else options.find { it.name == name }
        return voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS
    }

    fun close() {
        if (closed) return
        closed = true
        engine.stop()
        engine.shutdown()
    }
}

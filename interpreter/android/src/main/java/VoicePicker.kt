package app.interpreter.bili

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Button
import android.widget.TextView
import java.util.Locale

class VoicePicker(
    private val activity: Activity,
    selection: VoiceChoice,
    private val apply: (VoiceChoice, ChineseSpeech) -> Unit,
    private val onClose: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val engines = activity.speechEngines()
    private val content = activity.layoutInflater.inflate(R.layout.voices, null)
    private val engineButton = content.findViewById<Button>(R.id.choose_engine)
    private val voiceButton = content.findViewById<Button>(R.id.choose_voice)
    private val hint = content.findViewById<TextView>(R.id.voice_hint)
    private val preview = content.findViewById<Button>(R.id.preview_voice)
    private val dialog = AlertDialog.Builder(activity)
        .setTitle("音色与试听")
        .setView(content)
        .setNegativeButton("取消", null)
        .setPositiveButton("保存", null)
        .create()
    private var submenu: AlertDialog? = null
    private var candidate: ChineseSpeech? = null
    private var choice = selection
    private var previewId = 0
    private val save get() = dialog.getButton(AlertDialog.BUTTON_POSITIVE)

    fun show() {
        dialog.setOnDismissListener {
            submenu?.dismiss()
            candidate?.close()
            candidate = null
            onClose()
        }
        dialog.show()
        engineButton.setOnClickListener {
            val ids = listOf(null) + engines.keys.sortedBy { engines[it] }
            val labels = ids.map { engines[it] ?: "跟随系统" }
            choose("语音引擎", labels, ids.indexOf(choice.engine)) { i ->
                if (ids[i] != choice.engine || candidate == null) connect(choice.inEngine(ids[i]))
            }
        }
        voiceButton.setOnClickListener {
            val options = candidate?.options ?: return@setOnClickListener
            val labels = listOf("默认中文") + options.map {
                val kind = if (it.isNetworkConnectionRequired) "联网" else "本地"
                "${it.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE)} · $kind\n${it.name}"
            }
            choose("中文音色", labels, options.indexOfFirst { it.name == choice.name } + 1) { i ->
                stopPreview()
                choice = choice.copy(name = options.getOrNull(i - 1)?.name)
                showSelection()
            }
        }
        preview.setOnClickListener { audition() }
        save.setOnClickListener {
            val speech = candidate ?: return@setOnClickListener
            stopPreview()
            if (speech.select(choice.name)) {
                candidate = null
                apply(choice, speech)
                dialog.dismiss()
            } else hint.text = "无法使用该音色，请更换后再保存"
        }
        connect(choice)
    }

    private fun choose(title: String, labels: List<String>, index: Int, select: (Int) -> Unit) {
        submenu = AlertDialog.Builder(activity).setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), index) { d, i ->
                d.dismiss()
                select(i)
            }.setNegativeButton("取消", null).show()
    }

    private fun connect(newChoice: VoiceChoice) {
        candidate?.close()
        choice = newChoice
        engineButton.text = engines[choice.engine] ?: "跟随系统"
        voiceButton.text = "正在读取音色…"
        hint.text = ""
        voiceButton.isEnabled = false
        save.isEnabled = false
        preview.isEnabled = false
        candidate = ChineseSpeech(activity, choice.engine) { speech, ok ->
            if (speech !== candidate) return@ChineseSpeech
            if (!ok) {
                speech.close()
                candidate = null
                voiceButton.text = "没有可用的中文音色"
                hint.text = "请选择其他引擎，或在手机系统设置中安装中文语音包"
                return@ChineseSpeech
            }
            choice = choice.availableIn(speech.options.map { it.name })
            voiceButton.isEnabled = speech.options.isNotEmpty()
            save.isEnabled = true
            preview.isEnabled = true
            showSelection()
        }
    }

    private fun showSelection() {
        val options = candidate?.options ?: return
        val selected = options.find { it.name == choice.name }
        voiceButton.text = selected?.name ?: "默认中文"
        hint.text = when {
            options.isEmpty() -> "引擎仅提供默认中文语音"
            selected?.isNetworkConnectionRequired == true -> "联网音色，试听和配音时文字可能发送给该语音服务"
            selected == null -> "共 ${options.size} 种中文音色，点击上方选择"
            else -> selected.locale.getDisplayName(Locale.SIMPLIFIED_CHINESE) + " · 本地音色"
        }
    }

    private fun audition() {
        val speech = candidate ?: return
        stopPreview()
        if (!speech.select(choice.name)) {
            hint.text = "无法使用该音色，请更换音色"
            return
        }
        val id = "preview-$previewId"
        speech.engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {}
            override fun onDone(utteranceId: String) {}
            override fun onError(utteranceId: String) {
                main.post {
                    if (speech === candidate && utteranceId == "preview-$previewId")
                        hint.text = "试听失败，请检查语音包或网络"
                }
            }
        })
        showSelection()
        if (speech.engine.speak("你好，这是中文配音试听。今天的故事，从这里开始。",
                TextToSpeech.QUEUE_FLUSH, Bundle(), id) != TextToSpeech.SUCCESS)
            hint.text = "试听失败，请检查语音包或网络"
    }

    fun stopPreview() {
        previewId++
        candidate?.engine?.stop()
    }

    fun dismiss() = dialog.dismiss()
}

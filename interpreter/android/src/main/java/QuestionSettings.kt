package app.interpreter.bili

import android.content.Context

internal data class QuestionOptions(
    val account: ServiceConfig?, val model: String, val effort: String,
    val recognition: Recognition, val speech: ServiceConfig?, val context: QuestionContext
) {
    val service get() = account?.kind?.text ?: TextService.OFF
    fun answer(prompt: QuestionPrompt, session: String, stale: () -> Boolean): VideoAnswer {
        val target = checkNotNull(account) { "请先配置问答服务" }
        val go = service == TextService.GO
        var usage: ModelUsage? = null
        val content = ModelClient(session,stale).chat(textEndpoint(service,target.endpoint),
            if (service == TextService.LOCAL) "" else target.key,prompt.payload(model,effort),go,
            goTimeout=300_000,onUsage={ if (it.input >= 0) usage=it },logTag="VideoQuestion")
        if (stale()) throw TaskCancelled()
        return prompt.decode(content).copy(usage=usage)
    }
}

// Only stable service IDs and optional per-task overrides live here. Existing
// account credentials and the interpreter's selections are never copied back.
internal data class QuestionSettings(
    val serviceId: String = "", val model: String = "", val effort: String = "",
    val recognition: Recognition = Recognition.OFF, val speechId: String = "",
    val context: Int = 0, val input: Int = 0
) {
    fun options(services: ServiceDirectory): QuestionOptions {
        val text = services.texts.find { it.id == serviceId }
        val speech = services.asr.find { it.id == speechId && recognition == Recognition.CLOUD }
        val actual = text?.let { model.ifBlank { it.model } }.orEmpty()
        val reasoning = effort.takeIf { it in effortNames && text?.kind == ServiceKind.GO }.orEmpty()
        return QuestionOptions(text,actual,reasoning,
            if (recognition == Recognition.CLOUD && speech == null) Recognition.OFF else recognition,speech,
            QuestionContext.forModel(text?.kind,actual,context,input))
    }

    companion object {
        fun initial(services: ServiceDirectory, preferred: String, preferredModel: String,
                    recognition: Recognition, speechId: String): QuestionSettings {
            val text = services.texts.find { it.id == preferred } ?: services.texts.firstOrNull()
            val model = text?.let { if (it.id == preferred) preferredModel.ifBlank { it.model }
                else it.model }.orEmpty()
            val effort = when {
                text?.kind != ServiceKind.GO -> ""
                model == QUICK_FLASH -> "high"
                text.model == model -> text.effort
                else -> ""
            }
            return QuestionSettings(text?.id.orEmpty(),model,effort,recognition,speechId)
        }
    }
}

internal class QuestionPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("question-settings",Context.MODE_PRIVATE)
    var completionAlerts: Boolean
        get() = prefs.getBoolean("completion_alerts",false)
        set(value) { prefs.edit().putBoolean("completion_alerts",value).apply() }
    var recentLimit: Int
        get() = prefs.getInt("recent_limit",0).takeIf { it in recentSizes } ?: 0
        set(value) { require(value in recentSizes); prefs.edit().putInt("recent_limit",value).apply() }
    fun expanded(id: String) = prefs.getBoolean("expand-$id",false)
    fun expand(id: String, enabled: Boolean) {
        prefs.edit().apply { if (enabled) putBoolean("expand-$id",true) else remove("expand-$id") }.apply()
    }
    private val services = DubbingPreferences(context)
    fun directory() = runCatching { services.directory() }.getOrElse { ServiceDirectory(emptyList()) }

    fun read(directory: ServiceDirectory = directory()): QuestionSettings {
        val saved = prefs.getString("text",null)
        if (saved == null) {
            // Copy the initial selection once. Later changes to either task
            // can never reroute the other task to a different paid endpoint.
            val current = runCatching { services.read() }.getOrNull()
            return QuestionSettings.initial(directory,current?.routes?.translation.orEmpty(),current?.model.orEmpty(),
                current?.recognition ?: Recognition.OFF,current?.routes?.recognition.orEmpty()).also(::save)
        }
        val mode = prefs.getString("recognition",null)
        return QuestionSettings(saved,prefs.getString("model",null).orEmpty(),
            prefs.getString("effort",null).orEmpty(),Recognition.entries.find { it.name == mode } ?: Recognition.OFF,
            prefs.getString("speech",null).orEmpty(),prefs.getInt("context",0),prefs.getInt("input",0))
    }

    fun options(): QuestionOptions {
        val all = directory()
        return read(all).options(all)
    }

    fun save(value: QuestionSettings) {
        prefs.edit().putString("text",value.serviceId).putString("model",value.model)
            .putInt("context",value.context).putInt("input",value.input)
            .putString("effort",value.effort).putString("recognition",value.recognition.name)
            .putString("speech",value.speechId).apply()
    }
}

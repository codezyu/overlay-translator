package app.interpreter.bili

import android.content.Context
import org.json.JSONObject

data class ServiceProfile(val model: String, val key: String, val effort: String = "", val defaultModel: String = model) {
    fun effortFor(id: String) = effort.takeIf { defaultModel == id }.orEmpty()
    override fun toString() = "ServiceProfile(<redacted>)"
}

object OptionsCodec {
    fun encode(value: DubbingOptions): String {
        val profiles = JSONObject()
        for ((service, profile) in value.profiles + (value.service to ServiceProfile(value.model,value.textKey))) {
            profiles.put(service.name,JSONObject().put("model",profile.model).put("token",profile.key))
        }
        val json = JSONObject().put("asr",value.recognition.name).put("service",value.service.name)
            .put("profiles",profiles).put("endpoint",value.endpoint).put("workspace",value.workspace)
            .put("polish",value.polish).put("waitAll",value.waitAll).put("audioKey",value.audioKey)
        json.put("split",value.split.name).put("tone",value.tone.name)
            .put("splitModel",value.splitModel).put("toneModel",value.toneModel)
        json.put("review",value.review.name).put("reviewModel",value.reviewModel)
        json.put("prompts",encodePrompts(value.prompts))
        return json.toString()
    }

    fun decode(encoded: String): DubbingOptions {
        val json = JSONObject(encoded)
        val service = TextService.valueOf(json.getString("service"))
        val stored = json.getJSONObject("profiles")
        val profiles = TextService.values().filter { stored.has(it.name) }.associateWith {
            val profile = stored.getJSONObject(it.name)
            ServiceProfile(profile.getString("model"),profile.getString("token"))
        }
        val active = profiles.getValue(service)
        return DubbingOptions(Recognition.valueOf(json.getString("asr")),service,active.model,
            json.getString("endpoint"),json.getString("workspace"),json.getBoolean("polish"),
            json.getBoolean("waitAll"),json.getString("audioKey"),active.key,profiles,
            AnalysisMode.valueOf(json.optString("split","OFF")),AnalysisMode.valueOf(json.optString("tone","OFF")),
            json.optString("splitModel"),json.optString("toneModel"),decodePrompts(json.optJSONObject("prompts")),
            ReviewMode.valueOf(json.optString("review","AUTO")),json.optString("reviewModel"))
    }
}

// V2 stores only task choices. API keys and account defaults are resolved at use time.
object TaskOptionsCodec {
    fun encode(o: DubbingOptions): String {
        val routes = o.routes
        val go = JSONObject()
        for ((task,id) in routes.go) go.put(task.name,id)
        return JSONObject().put("asr",o.recognition.name).put("recognitionId",routes.recognition)
            .put("translationId",routes.translation).put("model",routes.translationModel).put("go",go)
            .put("polish",o.polish).put("waitAll",o.waitAll).put("quickDubbing",o.quickDubbing)
            .put("split",o.split.name).put("splitModel",o.splitModel)
            .put("tone",o.tone.name).put("toneModel",o.toneModel)
            .put("review",o.review.name).put("reviewModel",o.reviewModel)
            .put("prompts",encodePrompts(o.prompts)).toString()
    }

    fun decode(value: String, directory: ServiceDirectory): DubbingOptions {
        val j = JSONObject(value)
        val go = j.optJSONObject("go") ?: JSONObject()
        val routes = TaskRoutes(j.optString("translationId"),j.optString("recognitionId"),j.optString("model"),
            goTasks.filter { go.optString(it.name).isNotBlank() }.associateWith { go.getString(it.name) })
        return directory.resolve(DubbingOptions(
            recognition = Recognition.valueOf(j.optString("asr","OFF")), polish = j.optBoolean("polish"),
            waitAll = j.optBoolean("waitAll"), split = AnalysisMode.valueOf(j.optString("split","OFF")),
            tone = AnalysisMode.valueOf(j.optString("tone","OFF")), splitModel = j.optString("splitModel"),
            toneModel = j.optString("toneModel"), review = ReviewMode.valueOf(j.optString("review","AUTO")),
            reviewModel = j.optString("reviewModel"), prompts = decodePrompts(j.optJSONObject("prompts")),
            routes = routes, quickDubbing = j.optBoolean("quickDubbing",false)
        ))
    }
}

class DubbingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("dubbing-settings",Context.MODE_PRIVATE)

    fun directory(): ServiceDirectory = synchronized(prefs) {
        prefs.getString("services-v2",null)?.let { return ServiceDirectory.decode(it) }
        val old = prefs.getString("options-v1",null)?.let(OptionsCodec::decode) ?: DubbingOptions()
        val (services,options) = ServiceDirectory.migrate(old)
        // All three changes are one SharedPreferences transaction.
        prefs.edit().putString("services-v2",services.encode())
            .putString("tasks-v2",TaskOptionsCodec.encode(options)).remove("options-v1").apply()
        services
    }

    fun read(): DubbingOptions {
        val services = directory()
        return TaskOptionsCodec.decode(prefs.getString("tasks-v2","{}") ?: "{}",services)
    }

    fun save(options: DubbingOptions) {
        prefs.edit().putString("tasks-v2",TaskOptionsCodec.encode(options)).apply()
    }

    fun saveDirectory(services: ServiceDirectory) {
        prefs.edit().putString("services-v2",services.encode()).apply()
    }
}

package app.interpreter.bili

import android.content.Context
import org.json.JSONObject

data class ServiceProfile(val model: String, val key: String) {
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

class DubbingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("dubbing-settings",Context.MODE_PRIVATE)
    fun read(): DubbingOptions {
        val stored = prefs.getString("options-v1",null) ?: return DubbingOptions()
        return OptionsCodec.decode(stored)
    }
    fun save(options: DubbingOptions) {
        val editor = prefs.edit()
        if (options == DubbingOptions()) editor.clear()
        else editor.putString("options-v1",OptionsCodec.encode(options))
        editor.apply()
    }
}

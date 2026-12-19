package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class ServiceKind(
    val title: String,
    val text: TextService? = null,
    val tts: CloudProvider? = null
) {
    GO("OpenCode Go", TextService.GO),
    CUSTOM("自定义对话接口", TextService.CUSTOM),
    LOCAL("本机模型服务", TextService.LOCAL),
    DEEPSEEK("DeepSeek", tts = CloudProvider.DEEPSEEK),
    MIMO("小米 MiMo", tts = CloudProvider.MIMO),
    TENCENT("腾讯云 TokenHub", tts = CloudProvider.TENCENT),
    ALIYUN("阿里云百炼", tts = CloudProvider.ALIYUN);

    val abilities get() = when {
        text != null -> "文本模型"
        this == ALIYUN -> "语音合成 · 语音识别"
        else -> "语音合成"
    }
}

data class ServiceConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val kind: ServiceKind,
    val key: String = "",
    val model: String = "",
    val endpoint: String = "",
    val workspace: String = "",
    val singapore: Boolean = false,
    val effort: String = ""
) {
    override fun toString() = "ServiceConfig($kind, <redacted>)"

    val canRecognize get() = kind == ServiceKind.ALIYUN && !singapore && workspace.isNotBlank()
    val engine get() = kind.tts?.let { "${it.engine}/$id" }
    fun role(voice: CloudVoice) = RoleVoice(requireNotNull(engine), voice.sid)
    fun choice(sid: Int?) = VoiceChoice(requireNotNull(engine),
        requireNotNull(kind.tts).let { (it.voice(sid) ?: it.voices.first()).sid.toString() })

    fun problem(): String? = when {
        name.isBlank() -> "请输入配置名称"
        kind != ServiceKind.LOCAL && key.isBlank() -> "请填写 ${kind.title} 的 API Key"
        key.any { it.code !in 33..126 } -> "API Key 含空格或无效字符，请检查"
        kind.text != null && model.isBlank() -> "请选择或填写默认文本模型"
        kind == ServiceKind.CUSTOM && runCatching {
            DubbingOptions(service = TextService.CUSTOM, endpoint = endpoint).textUrl()
        }.isFailure -> "请填写完整的 HTTPS 对话地址"
        kind == ServiceKind.ALIYUN && workspace.isNotEmpty() &&
            !workspace.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9-]{0,62}")) -> "请只填写业务空间 ID，不要填写网址"
        else -> null
    }
}

// Task selections refer to stable ids. Names, URLs and credentials live only in the directory.
data class TaskRoutes(
    val translation: String = "",
    val recognition: String = "",
    val translationModel: String = "",
    val go: Map<PromptTask, String> = emptyMap()
) {
    fun id(task: PromptTask) = go[task] ?: translation
    fun references(id: String) = id == translation || id == recognition || id in go.values
}

val goTasks = listOf(PromptTask.REVIEW,PromptTask.SPLIT,PromptTask.TONE,PromptTask.CAST)

enum class TaskPreset(val title: String, val recognition: Recognition, val service: TextService) {
    SUBTITLES("只读中文字幕", Recognition.OFF, TextService.OFF),
    LOCAL("纯本地 · SenseVoice + 本机翻译服务", Recognition.SENSE, TextService.LOCAL),
    MIXED("混合 · SenseVoice + OpenCode Go", Recognition.SENSE, TextService.GO),
    CLOUD("云端 · 阿里云识别 + OpenCode Go", Recognition.CLOUD, TextService.GO)
}

class ServiceDirectory(val entries: List<ServiceConfig>) {
    init { require(entries.map { it.id }.distinct().size == entries.size) }
    // Keep partial legacy entries editable in service management, never selectable for a task.
    private val ready = entries.filter { it.problem() == null }
    val texts = ready.filter { it.kind.text != null }
    val go = texts.filter { it.kind == ServiceKind.GO }
    val asr = ready.filter { it.canRecognize }
    val voices = ready.filter { it.kind.tts != null }
    val prompts = PromptTask.entries.filter { if (it in goTasks) go.isNotEmpty() else texts.isNotEmpty() }
    val splitModes = AnalysisMode.entries.filter { it != AnalysisMode.GO || go.isNotEmpty() }

    fun recognitionModes(sense: Boolean, whisper: Boolean) = buildList {
        add(Recognition.OFF)
        if (sense) add(Recognition.SENSE)
        if (whisper) add(Recognition.WHISPER)
        if (asr.isNotEmpty()) add(Recognition.CLOUD)
    }

    fun presets(modes: List<Recognition>) = TaskPreset.entries.filter { preset ->
        preset.recognition in modes && (preset.service == TextService.OFF ||
            texts.any { it.kind.text == preset.service })
    }

    fun find(id: String) = entries.firstOrNull { it.id == id }
    fun cloud(engine: String?) = engine?.let { value -> voices.find { it.engine == value } }
    fun with(config: ServiceConfig): ServiceDirectory {
        require(entries.none { it.id != config.id && it.name.equals(config.name,true) }) { "配置名称已存在" }
        require(find(config.id)?.kind?.let { it == config.kind } != false)
        return ServiceDirectory(if (find(config.id) == null) entries + config
            else entries.map { if (it.id == config.id) config else it })
    }

    fun resolve(options: DubbingOptions): DubbingOptions {
        val routes = options.routes
        val translation = texts.find { it.id == routes.translation }
        val speech = asr.find { it.id == routes.recognition }
        val service = translation?.kind?.text ?: TextService.OFF
        val model = translation?.let { routes.translationModel.ifBlank { it.model } }.orEmpty()
        // Never substitute another key for a missing explicit selection.
        val accounts = goTasks.associateWith { task ->
            val binding = routes.go[task]
            val item = if (binding != null) go.find { it.id == binding }
                else translation?.takeIf { service == TextService.GO }
            val taskModel = if (binding == null && item != null) model else item?.model.orEmpty()
            ServiceProfile(taskModel, item?.key.orEmpty(), item?.effort.orEmpty(), item?.model.orEmpty())
        }
        return options.copy(
            recognition = if (options.recognition == Recognition.CLOUD && speech == null) Recognition.OFF else options.recognition,
            service = service, model = model, goEffort = translation?.effort.orEmpty(), goDefault = translation?.model.orEmpty(), endpoint = translation?.endpoint.orEmpty(),
            split = if (options.split == AnalysisMode.GO && accounts.getValue(PromptTask.SPLIT).key.isBlank())
                AnalysisMode.OFF else options.split,
            tone = if (options.tone == AnalysisMode.GO && accounts.getValue(PromptTask.TONE).key.isBlank())
                AnalysisMode.OFF else options.tone,
            review = if (options.review == ReviewMode.GO && accounts.getValue(PromptTask.REVIEW).key.isBlank())
                ReviewMode.OFF else options.review,
            workspace = speech?.workspace.orEmpty(), audioKey = speech?.key.orEmpty(),
            textKey = translation?.key.orEmpty(), profiles = emptyMap(), accounts = accounts
        )
    }

    fun encode(): String = JSONArray().apply {
        for (c in entries) put(JSONObject().put("id",c.id).put("name",c.name).put("kind",c.kind.name)
            .put("key",c.key).put("model",c.model).put("url",c.endpoint)
            .put("workspace",c.workspace).put("sg",c.singapore).put("effort",c.effort))
    }.toString()

    companion object {
        fun decode(value: String): ServiceDirectory {
            val a = JSONArray(value)
            return ServiceDirectory(List(a.length()) { index ->
                val o = a.getJSONObject(index)
                ServiceConfig(o.getString("id"), o.getString("name"), ServiceKind.valueOf(o.getString("kind")),
                    o.optString("key"), o.optString("model"), o.optString("url"), o.optString("workspace"),
                    o.optBoolean("sg"),o.optString("effort"))
            })
        }

        fun migrate(old: DubbingOptions): Pair<ServiceDirectory,DubbingOptions> {
            val items = mutableListOf<ServiceConfig>()
            val saved = old.profiles + (old.service to ServiceProfile(old.model,old.textKey))
            for (kind in ServiceKind.entries) {
                val service = kind.text ?: continue
                val profile = saved[service] ?: ServiceProfile("","")
                val url = if (service == TextService.CUSTOM) old.endpoint else ""
                if (old.service != service && profile.model.isBlank() && profile.key.isBlank() && url.isBlank()) continue
                items += ServiceConfig("legacy-${kind.name}", kind.title, kind, profile.key, profile.model, url)
            }
            if (old.audioKey.isNotBlank() || old.workspace.isNotBlank() || old.recognition == Recognition.CLOUD) {
                items += ServiceConfig("legacy-ASR", "阿里云百炼", ServiceKind.ALIYUN,
                    old.audioKey, workspace = old.workspace)
            }
            val directory = ServiceDirectory(items)
            val translation = directory.texts.find { it.kind.text == old.service }?.id.orEmpty()
            val go = directory.go.singleOrNull()
            val bindings = if (go == null || old.service == TextService.GO) emptyMap()
                else goTasks.associateWith { go.id }
            val routes = TaskRoutes(translation,
                if (old.recognition == Recognition.CLOUD) "legacy-ASR" else "", go = bindings)
            return directory to directory.resolve(old.copy(routes=routes))
        }
    }
}

fun android.content.Context.servicesOrEmpty(): ServiceDirectory =
    runCatching { DubbingPreferences(this).directory() }.getOrElse { ServiceDirectory(emptyList()) }

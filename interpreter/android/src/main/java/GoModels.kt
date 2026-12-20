package app.interpreter.bili

import android.app.AlertDialog
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

const val GO_ROOT = "https://opencode.ai/inference/go"
// Opt in per installation, without editing a service or changing the model.
// Only this exact model was verified to honour reasoning_effort=none via Go.
internal const val QUICK_FLASH = "deepseek-v4.1-flash"

internal fun DubbingOptions.quickFor(task: PromptTask, id: String = when (task) {
    PromptTask.SPLIT -> sentenceId
    PromptTask.TONE -> toneId
    else -> model
}): Boolean = quickDubbing && service == TextService.GO && model == QUICK_FLASH && id == QUICK_FLASH &&
    when (task) {
        PromptTask.TRANSLATE, PromptTask.POLISH -> true
        PromptTask.SPLIT -> split == AnalysisMode.GO
        PromptTask.TONE -> tone == AnalysisMode.GO
        else -> false
    }

internal fun DubbingOptions.requestEffort(task: PromptTask, id: String) =
    if (quickFor(task,id)) "none" else account(task).effortFor(id)
enum class AnalysisMode(val label: String) { OFF("关闭"), RULE("按标点和时间断句"), GO("OpenCode Go") }

data class GoModel(val id: String, val name: String, val efforts: List<String> = emptyList(),
                   val context: Int = 0, val input: Int = 0)

fun goCatalog(body: String): List<GoModel> {
    val data = JSONObject(body).getJSONArray("data")
    return (0 until data.length()).mapNotNull { i ->
        val m = data.getJSONObject(i)
        val id = m.optString("id").trim()
        if (id.isEmpty() || m.optString("type","chat") != "chat") null
        else {
            val capability = m.optJSONObject("capabilities")?.optJSONObject("reasoning")
            val levels = capability?.optJSONArray("effort")
            val choices = buildList {
                if (capability?.optBoolean("toggle") == true) add("none")
                if (levels != null) for (n in 0 until levels.length()) {
                    val level = levels.optString(n)
                    if (level in effortNames && level.isNotBlank()) add(level)
                }
            }
            val limits = m.optJSONObject("limit")
            GoModel(id,m.optString("name").ifBlank { id },choices.distinct(),
                limits?.optInt("context",0) ?: 0,limits?.optInt("input",0) ?: 0)
        }
    }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
}

val effortNames = linkedMapOf("" to "服务默认", "none" to "关闭", "minimal" to "最低",
    "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "最高")

fun JSONObject.withEffort(level: String) = apply {
    if (level.isNotBlank() && level in effortNames) put("reasoning_effort",level)
}

class GoPicker(private val page: PlayerPage) {
    private var models: List<GoModel> = emptyList()
    internal fun details(id: String) = models.find { it.id == id }
    private var loading = false
    fun button(parent: LinearLayout, target: EditText) =
        catalogButton(parent,"从 Go 模型列表选择") { show(target) }

    fun effort(parent: LinearLayout, target: EditText, initial: String): () -> String {
        var level = initial.takeIf { it in effortNames }.orEmpty()
        fun title() = "推理强度 · " + effortNames[level] + "   ›"
        val button = catalogButton(parent,title()) { button ->
            val id = target.text.toString().trim()
            val options = listOf("") + models.find { it.id == id }?.efforts.orEmpty()
            AlertDialog.Builder(page.host)
                .setTitle(if (options.size == 1) "该模型未提供可选档位" else "推理强度")
                .setSingleChoiceItems(options.map { effortNames.getValue(it) }.toTypedArray(),
                    options.indexOf(level)) { dialog,index ->
                    level = options[index]
                    button.text = title()
                    dialog.dismiss()
                }.setNegativeButton("取消",null).show()
        }
        target.addTextChangedListener(object: android.text.TextWatcher {
            private var last = target.text.toString().trim()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val id = s.toString().trim()
                if (id != last) { last = id; level = ""; button.text = title() }
            }
        })
        return { level }
    }

    private fun catalogButton(parent: LinearLayout, title: String, action: (android.widget.Button) -> Unit) =
        page.action(title).apply {
            parent.addView(this)
            setOnClickListener {
                if (loading) return@setOnClickListener
                if (models.isNotEmpty()) return@setOnClickListener action(this)
                val label = text
                loading = true
                text = "正在获取模型…"
                Thread {
                    val result = runCatching {
                        val c = URL("$GO_ROOT/v1/models").openConnection() as HttpURLConnection
                        try {
                            c.connectTimeout = 10000
                            c.readTimeout = 15000
                            c.inputStream.bufferedReader().use { goCatalog(it.readText()) }
                        } finally { c.disconnect() }
                    }
                    page.host.runOnUiThread {
                        loading = false
                        if (!page.dialog.isShowing || page.host.isDestroyed) return@runOnUiThread
                        text = label
                        models = result.getOrDefault(emptyList())
                        if (models.isEmpty()) Toast.makeText(page.host,"模型列表暂不可用",Toast.LENGTH_LONG).show()
                        else if (isShown) action(this)
                    }
                }.start()
            }
        }

    private fun show(target: EditText) {
        val items = models.map { if (it.name == it.id) it.id else "${it.name}\n${it.id}" }.toTypedArray()
        AlertDialog.Builder(page.host).setTitle("Go 文本模型 · 权限以账号为准")
            .setSingleChoiceItems(items,models.indexOfFirst { it.id == target.text.toString() }) { dialog,index ->
                target.setText(models[index].id)
                dialog.dismiss()
            }.setNegativeButton("取消", null).show()
    }
}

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
enum class AnalysisMode(val label: String) { OFF("关闭"), RULE("按标点和时间断句"), GO("OpenCode Go") }

data class GoModel(val id: String, val name: String)

fun goCatalog(body: String): List<GoModel> {
    val data = JSONObject(body).getJSONArray("data")
    return (0 until data.length()).mapNotNull { i ->
        val m = data.getJSONObject(i)
        val id = m.optString("id").trim()
        if (id.isEmpty() || m.optString("type","chat") != "chat") null
        else GoModel(id,m.optString("name").ifBlank { id })
    }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
}

class GoPicker(private val page: PlayerPage) {
    private var models: List<GoModel> = emptyList()
    private var loading = false
    fun button(parent: LinearLayout, target: EditText) = page.action("从 Go 模型列表选择").apply {
        parent.addView(this)
        setOnClickListener {
            if (loading) return@setOnClickListener
            if (models.isNotEmpty()) {
                show(target)
                return@setOnClickListener
            }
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
                    text = "从 Go 模型列表选择"
                    models = result.getOrDefault(emptyList())
                    if (models.isEmpty()) Toast.makeText(page.host,"列表暂不可用，可手动填写模型 ID",Toast.LENGTH_LONG).show()
                    else if (target.isShown) show(target)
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

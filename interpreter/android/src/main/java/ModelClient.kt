package app.interpreter.bili

import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

fun wav16(samples: FloatArray): ByteArray {
    val bytes = samples.size * 2
    val b = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
    b.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
    b.putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
    b.put("data".toByteArray()).putInt(bytes)
    samples.forEach { b.putShort((it * 32768).toInt().coerceIn(-32768, 32767).toShort()) }
    return b.array()
}

internal class ModelInputTooLong : IllegalStateException("请求内容过长")

// A missing cache statistic is different from a confirmed miss. Never log
// raw prompts, account identifiers, answer text or chains of thought.
internal fun modelUsage(response: JSONObject): ModelUsage {
    val usage = response.optJSONObject("usage")
    val input = usage?.optInt("prompt_tokens",-1) ?: -1
    val reasoning = usage?.optJSONObject("completion_tokens_details")?.optInt("reasoning_tokens",-1) ?: -1
    val cached = usage?.optJSONObject("prompt_tokens_details")?.optInt("cached_tokens",-1)
        ?.takeIf { it in 0..input } ?: usage?.optInt("prompt_cache_hit_tokens",-1)?.takeIf { it in 0..input } ?: -1
    return ModelUsage(input,usage?.optInt("completion_tokens",-1) ?: -1,reasoning,cached)
}

internal fun requestCounters(response: JSONObject, elapsed: Long) = modelUsage(response).counters(elapsed)
internal fun ModelUsage.counters(elapsed: Long) =
    "ms=$elapsed input=$input output=$output reasoning=$reasoning" + if (cached >= 0) " cached=$cached" else ""

// Only transport and the standard ASR request are shared. Every caller owns
// its session, cancellation check, message format and request timeout.
internal class ModelClient(private val session: String = UUID.randomUUID().toString(),
                           private val cancelled: () -> Boolean) {
    private companion object {
        val monitor = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    }

    fun chat(url: String, token: String, payload: JSONObject, go: Boolean = false,
                     goTimeout: Int = 180_000, waiting: ((Int) -> Unit)? = null,
                     onUsage: ((ModelUsage) -> Unit)? = null, logTag: String? = null): String {
        if (cancelled()) throw TaskCancelled()
        val c = URL(url).openConnection() as HttpURLConnection
        val started = android.os.SystemClock.elapsedRealtime()
        var lastSeconds = 0
        val watch = monitor.scheduleWithFixedDelay({
            if (cancelled()) c.disconnect()
            else if (waiting != null) {
                val seconds = ((android.os.SystemClock.elapsedRealtime()-started)/1000).toInt()
                if (seconds >= lastSeconds+5) {
                    lastSeconds = seconds
                    waiting(seconds)
                }
            }
        },500,500,java.util.concurrent.TimeUnit.MILLISECONDS)
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 12000
            c.readTimeout = if (go) goTimeout else 90000
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            if (token.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $token")
            if (go) c.setRequestProperty("x-opencode-session", session)
            val body = payload.toString().toByteArray()
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            when (val code = c.responseCode) {
                401, 403 -> {
                    val detail = if (go && code == 403) runCatching {
                        c.errorStream?.bufferedReader()?.use { reader ->
                            val data = CharArray(4096)
                            val read = reader.read(data)
                            if (read > 0) String(data,0,read) else ""
                        }
                    }.getOrNull() else null
                    error(modelAccessError(code,detail,payload.optString("model")))
                }
                408, 504 -> throw java.net.SocketTimeoutException()
                413 -> throw ModelInputTooLong()
                429 -> error("服务限流或额度不足，请稍后重试")
                !in 200..299 -> error("模型服务返回 HTTP $code")
            }
            val response = c.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            if (go && (waiting != null || onUsage != null || logTag != null)) {
                val usage = modelUsage(response)
                onUsage?.invoke(usage)
                android.util.Log.d(logTag ?: if (waiting != null) "GoScript" else "GoAnalysis",
                    usage.counters(android.os.SystemClock.elapsedRealtime()-started))
            }
            return response.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content").trim()
        } finally { watch.cancel(false); c.disconnect() }
    }

    fun recognize(workspace: String, audioKey: String, samples: FloatArray): String {
        check(workspace.matches(Regex("[a-zA-Z0-9-]{1,63}")) && audioKey.isNotBlank()) {
            "请配置阿里云北京工作空间和密钥"
        }
        val data = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav16(samples))
        val audio = JSONObject().put("type","input_audio").put("input_audio",JSONObject().put("data",data))
        val messages = JSONArray().put(JSONObject().put("role","user").put("content",JSONArray().put(audio)))
        return chat("https://$workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/chat/completions",
            audioKey, JSONObject().put("model","qwen3-asr-flash").put("messages",messages))
    }
}

internal fun textEndpoint(service: TextService, endpoint: String): String = when (service) {
        TextService.GO -> "$GO_ROOT/openai/v1/chat/completions"
        TextService.LOCAL -> "http://127.0.0.1:8080/v1/chat/completions"
        TextService.CUSTOM -> endpoint.also {
            val uri = java.net.URI(it)
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null)
        }
        TextService.OFF -> error("请在「字幕与翻译选项」中选择翻译服务")
    }

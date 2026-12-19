package app.interpreter.bili

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors

// No generated toString: requests carry a key or a short-lived, signed audio URL.
class SpeechRequest(val url: String, val body: JSONObject? = null, val key: String? = null)
class SpeechReply(val status: Int, val type: String, val bytes: ByteArray)

fun cloudRequest(c: ServiceConfig, v: CloudVoice, text: String): SpeechRequest {
    val p = requireNotNull(c.kind.tts)
    require(c.problem() == null && p.voice(v.sid) == v)
    val model = JSONObject().put("model",p.model)
    return when (p) {
        CloudProvider.DEEPSEEK -> SpeechRequest("https://api.deepseek.com/v1/tools/tts",
            JSONObject().put("text",text).put("voice_id",v.wireId).put("format","pcm"), c.key)
        CloudProvider.MIMO -> SpeechRequest("https://api.xiaomimimo.com/v1/chat/completions",
            model.put("messages",JSONArray().put(JSONObject().put("role","assistant").put("content",text)))
                .put("audio",JSONObject().put("format","wav").put("voice",v.wireId)).put("stream",false),c.key)
        CloudProvider.TENCENT -> SpeechRequest("https://tokenhub.tencentmaas.com/v1/tenlai/ttsproxy/text_to_voice",
            model.put("text",text).put("voice_setting",JSONObject().put("voice_id",v.wireId))
                .put("audio_setting",JSONObject().put("sample_rate",24000)).put("output_format","pcm"),c.key)
        CloudProvider.ALIYUN -> {
            val region = if (c.singapore) "ap-southeast-1" else "cn-beijing"
            val host = when {
                c.workspace.isNotEmpty() -> "${c.workspace}.$region.maas.aliyuncs.com"
                c.singapore -> "dashscope-intl.aliyuncs.com"
                else -> "dashscope.aliyuncs.com"
            }
            SpeechRequest("https://$host/api/v1/services/aigc/multimodal-generation/generation",
                model.put("input",JSONObject().put("text",text).put("voice",v.wireId).put("language_type","Auto")),c.key)
        }
    }
}

// One instance per job. A seek or change of voice cancels even a queued request.
class CloudSpeech(private val transport: ((SpeechRequest) -> SpeechReply)? = null) {
    @Volatile private var cancelled = false
    @Volatile private var active: HttpURLConnection? = null

    fun cancel() {
        cancelled = true
        active?.let { conn -> disconnect.execute { runCatching { conn.disconnect() } } }
    }

    private fun checkActive() {
        if (cancelled) throw CloudSpeechError("合成已取消")
    }

    private fun http(request: SpeechRequest): SpeechReply {
        val conn = URL(request.url).openConnection() as HttpURLConnection
        active = conn
        try {
            checkActive()
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 10000
            conn.readTimeout = 35000
            conn.useCaches = false
            if (request.body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Authorization","Bearer ${requireNotNull(request.key)}")
                conn.setRequestProperty("Content-Type","application/json")
                val body = request.body.toString().toByteArray()
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            if (status !in 200..299) return SpeechReply(status,"",ByteArray(0))
            if (conn.contentLengthLong > MAX_AUDIO_BYTES) throw CloudSpeechError("返回音频过大，请缩短句子")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(16384)
                while (true) {
                    checkActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (out.size()+n > MAX_AUDIO_BYTES) throw CloudSpeechError("返回音频过大，请缩短句子")
                    out.write(buffer,0,n)
                }
            }
            if (conn.contentLengthLong >= 0 && conn.contentLengthLong != out.size().toLong())
                throw CloudSpeechError("音频接收中断")
            return SpeechReply(status,conn.contentType.orEmpty(),out.toByteArray())
        } finally {
            active = null
            conn.disconnect()
        }
    }

    private fun send(request: SpeechRequest): SpeechReply {
        checkActive()
        val reply = transport?.invoke(request) ?: http(request)
        checkActive()
        when (reply.status) {
            401,403 -> if (request.key != null)
                throw CloudSpeechError("请检查 API Key、地域或模型权限",true)
                else throw CloudSpeechError("音频链接不可用，请重试")
            402,429 -> throw CloudSpeechError("额度不足或请求过快，请稍后重试",true)
            400,422 -> throw CloudSpeechError("内容、模型或音色参数未通过校验")
            !in 200..299 -> throw CloudSpeechError("服务返回 HTTP ${reply.status}")
        }
        if (reply.bytes.isEmpty()) throw CloudSpeechError("服务返回空音频")
        return reply
    }

    private fun media(reply: SpeechReply): ByteArray {
        val type = reply.type.lowercase()
        if ("json" in type || "html" in type || type.startsWith("text/") ||
            (reply.bytes[0].toInt() == '{'.code && reply.bytes.getOrNull(1)?.toInt() == '"'.code))
            throw CloudSpeechError("服务未返回音频，请检查配置和额度")
        return reply.bytes
    }

    private fun download(url: String, suffix: String): ByteArray {
        val secure = url.replaceFirst(Regex("^http://"),"https://")
        val uri = URI(secure)
        if (uri.scheme != "https" || uri.host?.lowercase()?.endsWith(suffix) != true ||
            uri.userInfo != null || uri.port !in listOf(-1,443)) throw CloudSpeechError("无效的音频下载地址")
        // The signed result URL is self-contained. Never forward the service API key.
        return media(send(SpeechRequest(secure)))
    }

    private fun synthesize(c: ServiceConfig, v: CloudVoice, text: String): CloudPcm {
        val reply = send(cloudRequest(c,v,text))
        val provider = requireNotNull(c.kind.tts)
        if (provider == CloudProvider.DEEPSEEK) return CloudPcm.parse(media(reply),24000)
        val json = JSONObject(String(reply.bytes,Charsets.UTF_8))
        if (json.has("error") && !json.isNull("error"))
            throw CloudSpeechError("服务拒绝了合成请求，请核对模型权限与余额")
        return when (provider) {
            CloudProvider.MIMO -> {
                val audio = json.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getJSONObject("audio")
                CloudPcm.parse(decodeAudio64(audio.getString("data")))
            }
            CloudProvider.TENCENT -> {
                val result = json.getJSONObject("data").getString("audio_url")
                val bytes = if (result.startsWith("https://") || result.startsWith("http://"))
                    download(result,".myqcloud.com") else decodeAudio64(result)
                CloudPcm.parse(bytes,24000)
            }
            CloudProvider.ALIYUN -> {
                val audio = json.getJSONObject("output").getJSONObject("audio")
                val bytes = if (!audio.isNull("url") && audio.optString("url").isNotBlank())
                    download(audio.getString("url"),".aliyuncs.com") else decodeAudio64(audio.getString("data"))
                CloudPcm.parse(bytes,24000)
            }
            else -> error("Unexpected provider")
        }
    }

    fun render(config: ServiceConfig, sid: Int, text: String, file: File): Boolean {
        val provider = config.kind.tts ?: throw CloudSpeechError("需要语音服务配置")
        val v = provider.voice(sid) ?: throw CloudSpeechError("音色不可用")
        config.problem()?.let { throw CloudSpeechError(it,true) }
        var total = 0
        val clips = try {
            cloudChunks(text,provider.limit).filter(::speakable).map {
                val clip = synthesize(config,v,it)
                total += clip.samples.size
                if (total > MAX_AUDIO_BYTES) throw CloudSpeechError("单句音频过长")
                clip
            }
        } catch (e: CloudSpeechError) { throw e }
        catch (_: java.net.SocketTimeoutException) { throw CloudSpeechError("合成超时，请检查网络") }
        catch (_: IOException) { throw CloudSpeechError("网络连接失败，请检查网络") }
        catch (_: Exception) { throw CloudSpeechError("未收到有效音频，请检查服务配置") }
        checkActive()
        file.writeBytes(CloudPcm.wav(clips))
        return true
    }

    companion object {
        private val disconnect = Executors.newSingleThreadExecutor()
    }
}

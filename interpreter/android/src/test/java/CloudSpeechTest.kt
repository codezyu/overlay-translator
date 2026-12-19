package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class CloudSpeechTest {
    private val pcm = ByteArray(960) { (it%50).toByte() }
    private val wav = CloudPcm.wav(listOf(CloudPcm.parse(pcm,24000)))
    private val source = "我用 ChatGPT 整理了这份报告，效率提高了百分之十。"
    private fun config(kind: ServiceKind) = ServiceConfig("acct","测试",kind,"test-only-key")
    private fun json(value: String) = SpeechReply(200,"application/json",value.toByteArray())
    private fun b64(data: ByteArray) = Base64.getEncoder().encodeToString(data)

    private fun render(s: CloudSpeech, c: ServiceConfig, line: String = source): ByteArray {
        val f = File.createTempFile("tts-test-",".wav")
        return try {
            assertTrue(s.render(c,c.kind.tts!!.voices.first().sid,line,f))
            f.readBytes()
        } finally { f.delete() }
    }

    @Test fun deepSeekSendsOriginalEnglishAndConvertsPcm() {
        val call = CloudSpeech { r ->
            assertEquals("https://api.deepseek.com/v1/tools/tts",r.url)
            assertEquals("test-only-key",r.key)
            assertEquals("tide",r.body!!.getString("voice_id"))
            assertEquals(source,r.body.getString("text"))
            assertEquals("pcm",r.body.getString("format"))
            assertFalse(r.toString().contains("test-only-key"))
            SpeechReply(200,"audio/pcm",pcm)
        }
        assertArrayEquals(wav,render(call,config(ServiceKind.DEEPSEEK)))
    }

    @Test fun mimoUsesAssistantAndReadsBase64Wav() {
        val call = CloudSpeech { r ->
            assertEquals("https://api.xiaomimimo.com/v1/chat/completions",r.url)
            val body = r.body!!
            assertEquals("mimo-v2.5-tts",body.getString("model"))
            assertEquals("白桦",body.getJSONObject("audio").getString("voice"))
            assertEquals("assistant",body.getJSONArray("messages").getJSONObject(0).getString("role"))
            assertEquals(source,body.getJSONArray("messages").getJSONObject(0).getString("content"))
            json("""{"choices":[{"message":{"audio":{"data":"${b64(wav)}"}}}]}""")
        }
        assertArrayEquals(wav,render(call,config(ServiceKind.MIMO)))
    }

    @Test fun tencentHandlesBothDocumentedFormatsWithOneKey() {
        val c = config(ServiceKind.TENCENT)
        for (remote in listOf(true,false)) {
            val call = CloudSpeech { r ->
                if (r.body != null) {
                    assertEquals(c.key,r.key)
                    assertTrue(r.url.startsWith("https://tokenhub.tencentmaas.com/"))
                    assertEquals("tenlai-tts-v1.0",r.body.getString("model"))
                    assertEquals("403021",r.body.getJSONObject("voice_setting").getString("voice_id"))
                    assertEquals(24000,r.body.getJSONObject("audio_setting").getInt("sample_rate"))
                    assertEquals("pcm",r.body.getString("output_format"))
                    val body = if (remote) "https://x.cos.ap-guangzhou.myqcloud.com/a.pcm?token=test" else b64(pcm)
                    json("""{"status":"completed","data":{"audio_url":"$body"}}""")
                } else {
                    assertNull(r.key)
                    SpeechReply(200,"application/octet-stream",pcm)
                }
            }
            assertArrayEquals(wav,render(call,c))
        }
    }

    @Test fun qwenUsesWorkspaceOrRegionAndDownloadsWithoutKey() {
        val c = config(ServiceKind.ALIYUN)
        for ((profile,host) in listOf(
            c to "dashscope.aliyuncs.com",
            c.copy(singapore=true) to "dashscope-intl.aliyuncs.com",
            c.copy(workspace="ws-t") to "ws-t.cn-beijing.maas.aliyuncs.com",
            c.copy(workspace="ws-t",singapore=true) to "ws-t.ap-southeast-1.maas.aliyuncs.com"
        )) {
            val call = CloudSpeech { r ->
                if (r.body != null) {
                    assertTrue(r.url.startsWith("https://$host/"))
                    assertEquals("qwen3-tts-flash",r.body.getString("model"))
                    assertEquals("Eldric Sage",r.body.getJSONObject("input").getString("voice"))
                    assertEquals("Auto",r.body.getJSONObject("input").getString("language_type"))
                    json("""{"output":{"audio":{"url":"http://bucket.oss-cn-beijing.aliyuncs.com/s.wav?token=test"}}}""")
                } else {
                    assertEquals("https://bucket.oss-cn-beijing.aliyuncs.com/s.wav?token=test",r.url)
                    assertNull(r.key)
                    SpeechReply(200,"audio/wav",wav)
                }
            }
            assertArrayEquals(wav,render(call,profile))
        }
    }

    @Test fun longCuesSplitAndStitchWithoutDroppingLettersOrAddingHeaders() {
        val line = "甲".repeat(99)+"🧭"+"乙".repeat(30)
        val parts = cloudChunks(line,100)
        assertEquals(line,parts.joinToString(""))
        assertTrue(parts.all { it.length <= 100 && !it.last().isHighSurrogate() })
        var count = 0
        val call = CloudSpeech {
            count++
            json("""{"status":"completed","data":{"audio_url":"${b64(wav)}"}}""")
        }
        val all = render(call,config(ServiceKind.TENCENT),line)
        assertEquals(2,count)
        assertArrayEquals(pcm+pcm,CloudPcm.parse(all).samples)
        assertEquals(all.size-8,ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN).getInt(4))
    }

    @Test fun rejectedRequestsAndMalformedAudioCannotBecomeCachedSpeech() {
        val c = config(ServiceKind.DEEPSEEK)
        for (reply in listOf(SpeechReply(200,"audio/pcm",ByteArray(63)), json("""{"error":"test-only-key"}"""),
            SpeechReply(200,"audio/wav",wav.copyOf(53)),SpeechReply(403,"",c.key.toByteArray()))) {
            val e = runCatching { render(CloudSpeech { reply },c) }.exceptionOrNull()
            assertTrue(e is CloudSpeechError)
            assertFalse(e.toString().contains(c.key))
            assertEquals(reply.status == 403,(e as CloudSpeechError).suspendService)
        }
        for (url in listOf("https://bad.example/", "https://x.aliyuncs.com.bad.example/file","file:///secret")) {
            var n = 0
            val call = CloudSpeech { n++; json("""{"output":{"audio":{"url":"$url"}}}""") }
            assertTrue(runCatching { render(call,config(ServiceKind.ALIYUN)) }.isFailure)
            assertEquals(1,n)
        }
    }

    @Test fun cancellationPreventsOutboundAndLateWrites() {
        var n = 0
        lateinit var call: CloudSpeech
        call = CloudSpeech {
            n++
            call.cancel()
            SpeechReply(200,"audio/pcm",pcm)
        }
        repeat(2) { assertTrue(runCatching { render(call,config(ServiceKind.DEEPSEEK)) }.isFailure) }
        assertEquals(1,n)
    }
}

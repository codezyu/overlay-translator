package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DubbingTest {
    @Test fun englishOutputCannotPassAsChineseScript() {
        assertTrue(englishScript(listOf("What are you", "doing here today?")))
        assertTrue(englishScript(listOf("Okay, let's get started with this new project.", "嗯")))
        assertFalse(englishScript(listOf("今天我们学习 Android Studio 和 OpenCode Go。")))
        assertFalse(englishScript(listOf("OpenAI", "GPT-4", "123")))
        assertFalse(englishScript(emptyList()))
    }

    @Test fun seekingDoesNotMarkMissingMinutesComplete() {
        val done = BooleanArray(60) { it < 12 }
        assertEquals(40,nextMinute(done,2400000))
        done[40] = true
        assertEquals(41,nextMinute(done,2400000))
        done[41] = true
        assertEquals(12,nextMinute(done,2400000))
    }

    @Test fun gapAndSilentMinuteAreDifferent() {
        val t = ScriptTimeline(150000)
        t.publish(2,listOf(Cue(121000,123000,"末句")))
        assertNull(t.view(0))
        val end = t.view(121000)
        t.publish(0,listOf(Cue(100,250,"开头")))
        assertSame(end,t.view(121000))
        assertFalse(t.ready(60000))
        assertEquals(listOf("开头"),t.view(0)!!.lines)
        t.publish(1,emptyList())
        assertTrue(t.complete)
        assertTrue(t.ready(60000))
        assertEquals(listOf("开头","末句"),t.view(60000)!!.lines)
    }

    @Test fun extensionDoesNotResetCursor() {
        val q = SpeechQueue(longArrayOf(0,100,120,200),0,0)
        q.advance()
        q.extend(longArrayOf(0,100,120,200,300,400))
        assertEquals(1,q.next)
        q.advance()
        assertFalse(q.due(299))
        assertTrue(q.due(300))
    }

    @Test fun cloudAudioHasCorrectHeaderAndSaturation() {
        val wav = ByteBuffer.wrap(wav16(floatArrayOf(-2f,0f,2f))).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16000,wav.getInt(24))
        assertEquals(6,wav.getInt(40))
        assertEquals(-32768,wav.getShort(44).toInt())
        assertEquals(32767,wav.getShort(48).toInt())
    }

    @Test fun rejectEmptySpeechAndBrokenGeneratedAudio() {
        assertFalse(speakable(" ……！？—🎵 "))
        assertTrue(speakable("第 2 句。"))
        assertTrue(speakable("ABC"))
        val dir = java.nio.file.Files.createTempDirectory("bad-audio").toFile()
        try {
            val target = dir.resolve("voice-1.wav")
            assertFalse(DubbingAudioCache(dir).render("baker",target) {
                target.writeBytes(ByteArray(100))
                true
            })
        } finally { dir.deleteRecursively() }
    }

    @Test fun cachedAudioSurvivesQueueCleanupAndRejectsCorruption() {
        val dir = java.nio.file.Files.createTempDirectory("dubbing").toFile()
        try {
            val cache = DubbingAudioCache(dir)
            val scratch = dir.resolve("active.wav")
            var calls = 0
            fun synth(): Boolean {
                calls++
                scratch.writeBytes(wav16(floatArrayOf(0.1f,0.2f)))
                return true
            }
            assertTrue(cache.render("voice-a",scratch,::synth))
            scratch.delete()
            assertTrue(cache.render("voice-a",scratch,::synth))
            assertEquals(1,calls)
            dir.resolve("dubbing-audio").listFiles()!!.single().writeText("broken")
            assertTrue(cache.render("voice-a",scratch,::synth))
            assertTrue(cache.render("voice-b",scratch,::synth))
            assertEquals(3,calls)
        } finally { dir.deleteRecursively() }
    }

    @Test fun translationMatchesIdsAndRejectsMissingOrInventedLines() {
        val input = listOf("one","two")
        assertEquals(listOf("一","二"),parseTranslation(input,"""{"1":"二","0":"一"}""",false))
        assertTrue(runCatching { parseTranslation(input,"""{"0":"一"}""",false) }.isFailure)
        assertTrue(runCatching { parseTranslation(input,"""{"0":"一","2":"三"}""",false) }.isFailure)
        assertTrue(runCatching { parseTranslation(input,"""{"0":"一","1":null}""",false) }.isFailure)
    }

    @Test fun punctuationCannotRewriteChineseDialogue() {
        val input = listOf("你好","你说呢")
        assertEquals(listOf("你好！","你说呢"),parseTranslation(input,
            """{"0":"你好！","1":"完全改写了"}""",true))
    }

    @Test fun rejectInsecureCustomEndpoint() {
        assertTrue(runCatching { DubbingOptions(service=TextService.CUSTOM,
            endpoint="http://example.org/v1/chat/completions").textUrl() }.isFailure)
    }
}

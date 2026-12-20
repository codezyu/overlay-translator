package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class PersonalSpeechTest {
    private val voice = VoicePack("personal-a","A","",VoicePackKind.ZONOS,1,"",emptyList(),emptyList())

    @Test fun chooseAlignmentFromSpokenContentWithoutRewritingReplies() {
        for (text in listOf("好！", "啊。", "“不？”", "是……")) {
            assertEquals(PersonalSpeech.SINGLE, PersonalSpeech.forText(text))
        }
        for (text in listOf("就是……", "对，对。", "你说呢？", "当然可以！")) {
            val plan = PersonalSpeech.forText(text)
            assertEquals(PersonalSpeech.SHORT, plan)
            assertTrue(plan.aligned)
            assertFalse(plan.direct)
        }
        val reply = PersonalSpeech.forText("对，对，终于成了。")
        assertTrue(reply.aligned)
        assertTrue(reply.direct)
        for (text in listOf(null, "", "……", "AI", "说 AI", "1.2", "好2", "十％", "♪", "我记得我们两年前就在准备这期节目。")) {
            assertFalse(PersonalSpeech.forText(text).aligned)
        }
    }

    @Test fun preserveUnrelatedAudioAndSeparateTheCorrectedRoleAndLine() {
        fun old(text: String) = "sherpa-1.13.8|personal-a|[]|0|$text"
        val text = "就是……"
        val fixed = localSpeechKey(voice,0,text)
        assertNotEquals(old(text),fixed)
        assertNotEquals(fixed,localSpeechKey(voice.copy(id="personal-b"),0,text))
        assertNotEquals(fixed,localSpeechKey(voice,1,text))
        assertNotEquals(fixed,localSpeechKey(voice,0,"就是。"))
        for (kind in VoicePackKind.entries - VoicePackKind.ZONOS)
            assertEquals(old(text),localSpeechKey(voice.copy(kind=kind),0,text))
        for (other in listOf("I use an iPhone.","这是原来能够正常朗读的一段长句。"))
            assertEquals(old(other),localSpeechKey(voice,0,other))
        val dir = Files.createTempDirectory("aligned-voice").toFile()
        try {
            val file = dir.resolve("line.wav")
            val cache = DubbingAudioCache(dir)
            fun audio(frames: Int): Boolean {
                file.writeBytes(wav16(FloatArray(frames){.1f}))
                return true
            }
            assertTrue(cache.render(old(text),file) { audio(32000) })
            assertTrue(cache.render(fixed,file) { audio(12345) })
            assertTrue(cache.render(fixed,file) { error("generated twice") })
            assertEquals(44L + 2L*12345,file.length())
        } finally { dir.deleteRecursively() }
    }

    @Test fun oneSyllableDropsOnlyAnExtraVoiceAfterSilence() {
        for (rate in listOf(8000,16000,44100,48000)) {
            val frame = rate / 50
            val samples = ShortArray(frame * 50) { i ->
                when (i / frame) {
                    in 6..16 -> 4200
                    in 17..28 -> 70
                    in 29..45 -> 1700
                    else -> 0
                }
            }
            val result = singleSyllable(samples,rate)
            assertTrue(result.size in frame*20..frame*28)
            assertArrayEquals(samples.copyOf(result.size),result)
        }
    }

    @Test fun sustainedWordsBriefDipsAndBackgroundNoiseArePreserved() {
        val frame = 320
        for (samples in listOf(
            ShortArray(60000) { 2200 },
            ShortArray(16000),
            ShortArray(16000) { if (it / frame in 16..19) 0 else 3500 },
            ShortArray(16000) { if (it / frame in 16..28) 1 else 18 },
            ShortArray(16000) { if (it / frame < 16) 2900 else if (it / frame == 37) 1900 else 9 },
            ShortArray(16000) { if (it / frame == 3 || it / frame > 20) 2500 else 0 },
            ShortArray(16000) { if (it / frame in 1..7 step 2 || it / frame > 22) 1700 else 0 },
        )) assertSame(samples,singleSyllable(samples,16000))
    }

    @Test fun completionPreservesBothWordsAndFadesOnlyTheEdges() {
        fun yesYes() = wav16(FloatArray(16000) { if (it in 4800 until 9600) 0f else .25f })
        val untouched = yesYes()
        for (mode in listOf(PersonalSpeech.SHORT,PersonalSpeech.REPLY)) {
            val wav = mode.finish(yesYes())
            val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(untouched.size,wav.size)
            assertEquals(0,b.getShort(44).toInt())
            assertEquals(0,b.getShort(wav.size-2).toInt())
            assertArrayEquals(untouched.copyOfRange(172,wav.size-128),wav.copyOfRange(172,wav.size-128))
        }
        val one = PersonalSpeech.SINGLE.finish(yesYes())
        val b = ByteBuffer.wrap(one).order(ByteOrder.LITTLE_ENDIAN)
        assertTrue(one.size < untouched.size)
        assertEquals(one.size-8,b.getInt(4))
        assertEquals(one.size-44,b.getInt(40))
        assertEquals(0,b.getShort(one.size-2).toInt())
        assertSame(untouched,PersonalSpeech.STANDARD.finish(untouched))
        assertArrayEquals(yesYes(),untouched)
        val embedding = ByteArray(896){1}
        assertSame(embedding,PersonalSpeech.forText(null).finish(embedding))
        assertSame(embedding,PersonalSpeech.SHORT.finish(embedding))
    }
}

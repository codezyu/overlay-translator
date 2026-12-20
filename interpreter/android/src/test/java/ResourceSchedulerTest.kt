package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class ResourceSchedulerTest {
    @Test fun fillingAnEarlierGapDoesNotImplyReplayingOrSynthesizingTheRestOfTheVideo() {
        val resume = 3_469_699L
        val done = BooleanArray(152) { it < 62 || it >= 104 }
        val end = contiguousEnd(done,emptyMap(),FAST_SLOT,resume,4_541_000L)
        assertEquals(4_541_000L,end)
        val r = ResourceScheduler()
        val budget = r.scriptBudget(BatchPacer(),resume,end,true,1.0,true,false)
        assertEquals("后续脚本 17:51",budget.reserveLabel())
        assertEquals("补齐前段 31:00 · 正在翻译",scriptActivity(62,FAST_SLOT,resume,"正在翻译"))
        assertEquals("正在翻译",scriptActivity(115,FAST_SLOT,resume,"正在翻译"))
        r.playback(1L,resume,resume+4300,1.0,true,false)
        assertEquals("配音可播 00:04",r.scriptBudget(BatchPacer(),resume,end,false,1.0,true,false).reserveLabel())
    }

    @Test fun urgentWorkCanOverlapButHealthyBuffersDoNotNeedExtraJobs() {
        val r = ResourceScheduler()
        r.playback(0,20_000,23_000,1.0,true,false)
        assertTrue(r.canSynthesize(1,true,false))
        assertFalse(r.canSynthesize(2,true,false))
        r.playback(1000,20_000,36_000,1.0,true,false)
        assertFalse(r.canSynthesize(1,true,false))
        r.playback(2000,20_000,36_000,2.0,true,false)
        assertTrue(r.canSynthesize(1,true,false))
        assertTrue(r.canSynthesize(0,false,true))
        assertFalse(r.canSynthesize(1,true,true))
    }

    @Test fun memoryPressureKeepsTheCurrentSentenceAndReopensAfterRecovery() {
        val r = ResourceScheduler()
        assertTrue(r.shouldWarm("personal-b"))
        assertFalse(r.shouldWarm("melo-zh-en"))
        r.memoryPressure(100)
        assertTrue(r.tight)
        assertFalse(r.spare)
        assertFalse(r.shouldWarm("personal-b"))
        assertEquals(0L,r.horizon(1.0))
        assertTrue(r.canSynthesize(0,true,false))
        assertFalse(r.canSynthesize(1,true,false))
        assertEquals(1,r.recognitionAhead(10))
        assertEquals(FAST_SLOT,r.scriptBudget(BatchPacer(),0,240_000,true,1.0,true,false).mediaMs)
        r.update(32_000,22_000,1.0,true,false)
        assertTrue(r.shouldWarm("personal-b"))
        assertFalse(r.spare)
        r.update(34_000,22_000,1.0,true,false)
        assertTrue(r.spare)
        assertEquals(10,r.recognitionAhead(12))
    }

    @Test fun scriptsRespectAudioHolesButFullFilmAndPauseUseTheScript() {
        val r = ResourceScheduler()
        val p = BatchPacer()
        r.playback(1,10_000,11_000,1.0,true,false)
        fun plan(paused: Boolean, voice: Boolean=true, waitAll: Boolean=false) =
            r.scriptBudget(p,10_000,210_000,paused,1.0,voice,waitAll)
        assertEquals(ScriptBudget(30_000,1000,true),plan(false))
        assertEquals(ScriptBudget(300_000,200_000,false),plan(true))
        assertEquals(plan(true),plan(false,false))
        assertEquals(plan(true),plan(false,true,true))
        r.update(2,5_000,1.0,true,true)
        assertEquals(FAST_SLOT,plan(false,false).mediaMs)
        assertEquals(1,r.recognitionAhead(4))
        r.reset()
        assertFalse(plan(false).usesAudio)
    }

    @Test fun serviceEffortCustomTasksAndSpeakerSettingsRemainIndependent() {
        val tasks = listOf(PromptTask.TRANSLATE,PromptTask.SPLIT,PromptTask.TONE,PromptTask.CAST)
        val opts = DubbingOptions(service=TextService.GO,model="model",goEffort="high",
            prompts=tasks.associateWith { PromptProfile("自定",mapOf("自定" to "使用${it.name}自定词")) })
        val withCast = opts.jointScriptPrompt(CastConfig(max=2,background="测试访谈",names=mapOf(0 to "嘉宾甲")))
        tasks.forEach { assertTrue(withCast.contains(opts.prompt(it))) }
        assertTrue(withCast.contains("测试访谈"))
        assertTrue(withCast.contains("嘉宾甲"))
        assertEquals("high",opts.goProfile.effortFor("model"))
        val noCast = opts.jointScriptPrompt(null)
        assertFalse(noCast.contains("cast"))
        assertFalse(noCast.contains(opts.prompt(PromptTask.CAST)))
        for (s in listOf(withCast,noCast)) {
            val row = parseRendered(listOf("ChatGPT?"),s.substringAfter("示例"),false).single()
            assertEquals("question",row.prosody?.getString("tone"))
            assertTrue(row.spoken.contains("恰特吉皮提"))
            assertEquals(if (s == withCast) 1 else 0,row.cast.size)
        }
    }

    @Test fun countersNeverContainResponseText() {
        val response = org.json.JSONObject("""{"choices":[{"secret":"private"}],"usage":{"prompt_tokens":42,
            "completion_tokens":77,"completion_tokens_details":{"reasoning_tokens":60}}}""")
        assertEquals("ms=200 input=42 output=77 reasoning=60",requestCounters(response,200))
        assertEquals("ms=0 input=-1 output=-1 reasoning=-1",requestCounters(org.json.JSONObject(),0))
    }
}

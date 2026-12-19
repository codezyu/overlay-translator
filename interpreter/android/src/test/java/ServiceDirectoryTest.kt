package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class ServiceDirectoryTest {
    private val first = ServiceConfig("go-a","Go 个人",ServiceKind.GO,"token-a","model-1")
    private val second = ServiceConfig("go-b","Go 备用",ServiceKind.GO,"token-b","model-1")
    private val speech = ServiceConfig("mimo","MiMo",ServiceKind.MIMO,"tts-only")
    private val ali = ServiceConfig("ali","百炼",ServiceKind.ALIYUN,"asr-key",workspace="ws-demo")
    private val directory = ServiceDirectory(listOf(first,second,speech,ali))

    @Test fun twoAccountsWithSameModelStayIndependent() {
        val links = TaskRoutes(first.id,ali.id,go = mapOf(PromptTask.SPLIT to second.id,PromptTask.CAST to second.id))
        val selected = directory.resolve(DubbingOptions(Recognition.CLOUD,split=AnalysisMode.GO,routes=links))
        assertEquals("token-a",selected.textKey)
        assertEquals("token-b",selected.account(PromptTask.SPLIT).key)
        assertEquals("token-b",selected.account(PromptTask.CAST).key)
        assertEquals("token-a",selected.account(PromptTask.TONE).key)
        assertEquals("asr-key",selected.audioKey)
        assertFalse(selected.combineSplit(false))
        val encoded = TaskOptionsCodec.encode(selected)
        assertFalse(encoded.contains("token-a"))
        assertFalse(encoded.contains("token-b"))
        assertFalse(encoded.contains("asr-key"))
        val renamed = directory.with(second.copy(name="Go 工作",key="rotated"))
        val restored = TaskOptionsCodec.decode(encoded,ServiceDirectory.decode(renamed.encode()))
        assertEquals(first.key,restored.textKey)
        assertEquals("rotated",restored.account(PromptTask.SPLIT).key)
        assertEquals("rotated",restored.account(PromptTask.CAST).key)
        assertEquals("Go 工作",renamed.find("go-b")!!.name)
    }

    @Test fun translationOverrideAppliesOnlyToFollowers() {
        val links = TaskRoutes(first.id,translationModel="model-2",go=mapOf(PromptTask.TONE to first.id))
        val current = directory.resolve(DubbingOptions(split=AnalysisMode.GO,tone=AnalysisMode.GO,routes=links))
        assertEquals("model-2",current.model)
        assertEquals("model-2",current.sentenceId)
        assertEquals("model-1",current.toneId)
        assertTrue(current.combineSplit(false))
        assertFalse(current.copy(splitModel="model-3").combineSplit(false))
        assertEquals(current,TaskOptionsCodec.decode(TaskOptionsCodec.encode(current),directory))
    }

    @Test fun wrongServiceTypesAndRemovedBindingsNeverBorrowKeys() {
        val routes = TaskRoutes(speech.id,first.id,go=mapOf(PromptTask.CAST to speech.id))
        val bad = directory.resolve(DubbingOptions(Recognition.CLOUD,routes=routes))
        assertEquals(TextService.OFF,bad.service)
        assertEquals(Recognition.OFF,bad.recognition)
        assertEquals("",bad.account(PromptTask.CAST).key)
        assertNull(directory.cloud(first.engine))
        assertEquals(listOf(first,second),directory.texts)
        assertEquals(listOf(ali),directory.asr)
        assertEquals(listOf(speech,ali),directory.voices)
        val missing = directory.resolve(DubbingOptions(routes=TaskRoutes(first.id,go=mapOf(PromptTask.SPLIT to "deleted"))))
        assertEquals("",missing.account(PromptTask.SPLIT).key)
        assertFalse(ali.copy(singapore=true).canRecognize)
        assertNotNull(ali.copy(workspace="ws.fake.io/").problem())
        assertTrue(runCatching { directory.with(second.copy(name=first.name)) }.isFailure)
        assertFalse(first.toString().contains(first.key))
    }

    @Test fun upgradePreservesDisabledAndActiveAccountsPromptsAndModelChoices() {
        val old = DubbingOptions(Recognition.CLOUD,TextService.CUSTOM,"manual","https://demo.example/v1/chat/completions",
            "ws-kept",true,true,"legacy-voice","legacy-custom",
            mapOf(TextService.GO to ServiceProfile("go-default","legacy-go")),
            AnalysisMode.GO,AnalysisMode.GO,"split","tone",review=ReviewMode.GO,reviewModel="review")
        val (configs,settings) = ServiceDirectory.migrate(OptionsCodec.decode(OptionsCodec.encode(old)))
        val restored = TaskOptionsCodec.decode(TaskOptionsCodec.encode(settings),ServiceDirectory.decode(configs.encode()))
        assertEquals("legacy-go",restored.account(PromptTask.SPLIT).key)
        assertEquals("legacy-go",restored.account(PromptTask.CAST).key)
        assertEquals("legacy-custom",restored.textKey)
        assertEquals("legacy-voice",restored.audioKey)
        assertEquals(old.endpoint,restored.textUrl())
        assertEquals("ws-kept",restored.workspace)
        assertTrue(restored.polish && restored.waitAll)
        assertEquals("split",restored.sentenceId)
        assertEquals("tone",restored.toneId)
        assertEquals("review",restored.reviewId)
        val (all,disabled) = ServiceDirectory.migrate(old.copy(service=TextService.OFF,model="",textKey=""))
        assertEquals(TextService.OFF,disabled.service)
        assertEquals("legacy-go",disabled.account(PromptTask.REVIEW).key)
        assertEquals("legacy-go",all.go.single().key)
    }

    @Test fun activeGoMigrationRetainsJointTranslation() {
        val original = DubbingOptions(service=TextService.GO,model="qwen",textKey="token",split=AnalysisMode.GO)
        val (all,settings) = ServiceDirectory.migrate(original)
        assertTrue(settings.combineSplit(false))
        assertEquals("token",settings.goProfile.key)
        assertEquals("token",settings.account(PromptTask.TONE).key)
        assertEquals("",settings.routeTag(PromptTask.TRANSLATE))
        assertEquals(1,all.go.size)
        val clean = TaskOptionsCodec.decode(TaskOptionsCodec.encode(DubbingOptions()),all)
        assertTrue(clean.textKey.isEmpty())
        assertEquals("token",all.go.single().key)
    }

    @Test fun automaticCastingStaysOnSelectedAccountAndManualVoicesCanMix() {
        val v = speech.kind.tts!!.voices
        val preferred = speech.role(v[1])
        val ids = listOf(0,1,2)
        val config = CastConfig(min=3,max=3,types="MMF")
        val plan = mixedCastVoices(ids,emptyList(),preferred,emptyMap(),config,directory)
        assertEquals(preferred,plan[0])
        assertEquals(3,plan.values.distinct().size)
        assertTrue(plan.values.all { it.packId == speech.engine })
        assertEquals(VoiceType.F,speech.kind.tts.voice(plan.getValue(2).sid)!!.gender)
        val pinned = mapOf(1 to ali.role(ali.kind.tts!!.voices.first()))
        val mixed = mixedCastVoices(ids,emptyList(),preferred,pinned,config,directory)
        assertEquals(pinned[1],mixed[1])
        assertEquals(speech.engine,mixed[2]?.packId)
        assertTrue(mixedCastVoices(ids,emptyList(),null,emptyMap(),config,directory).isEmpty())
        assertEquals(pinned,mixedCastVoices(ids,emptyList(),null,pinned,config,directory))
        assertFalse(directory.accepts(preferred.copy(sid=-1)))
    }
}

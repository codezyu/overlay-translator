package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class TaskChoiceTest {
    private val go = ServiceConfig("go","个人",ServiceKind.GO,key="token",model="some-model")
    private val tts = ServiceConfig("ali","合成",ServiceKind.ALIYUN,key="voice")
    private val local = ServiceConfig("local","本机",ServiceKind.LOCAL,model="optional")

    @Test fun emptyDirectoryOnlyOffersBuiltInTasksAndInstalledRecognizers() {
        val d = ServiceDirectory(emptyList())
        assertTrue(d.texts.isEmpty() && d.voices.isEmpty() && d.asr.isEmpty() && d.prompts.isEmpty())
        assertEquals(listOf(AnalysisMode.OFF,AnalysisMode.RULE),d.splitModes)
        val none = d.recognitionModes(false,false)
        assertEquals(listOf(Recognition.OFF),none)
        assertEquals(listOf(TaskPreset.SUBTITLES),d.presets(none))
        assertEquals(listOf(Recognition.OFF,Recognition.WHISPER),d.recognitionModes(false,true))
    }

    @Test fun incompleteLegacyProfilesRemainEditableButCannotBeSelected() {
        val old = DubbingOptions(Recognition.CLOUD,TextService.GO,model="old",workspace="ws-personal",
            split=AnalysisMode.GO,tone=AnalysisMode.GO,review=ReviewMode.GO)
        val (d,options) = ServiceDirectory.migrate(old)
        assertEquals(2,d.entries.size)
        assertNotNull(d.find("legacy-GO")!!.problem())
        assertTrue(d.go.isEmpty() && d.asr.isEmpty() && d.texts.isEmpty() && d.voices.isEmpty())
        assertEquals(Recognition.OFF,options.recognition)
        assertEquals(TextService.OFF,options.service)
        assertEquals(AnalysisMode.OFF,options.split)
        assertEquals(AnalysisMode.OFF,options.tone)
        assertEquals(ReviewMode.OFF,options.review)
        val fixed = d.with(d.find("legacy-GO")!!.copy(key="fixed"))
        assertEquals("old",fixed.texts.single().model)
        assertEquals(PromptTask.entries,fixed.prompts)
    }

    @Test fun speechOnlyDoesNotAdvertiseTextAnalysisOrAsr() {
        for (c in listOf(tts,tts.copy(singapore=true,workspace="ws-test"),tts.copy(kind=ServiceKind.MIMO))) {
            val d = ServiceDirectory(listOf(c))
            assertEquals(listOf(c),d.voices)
            assertTrue(d.prompts.isEmpty() && d.texts.isEmpty() && d.go.isEmpty())
            assertFalse(Recognition.CLOUD in d.recognitionModes(true,true))
            assertFalse(AnalysisMode.GO in d.splitModes)
        }
    }

    @Test fun textAndAsrPresetsRequireEveryDependency() {
        val ali = tts.copy(workspace="ws-test")
        val d = ServiceDirectory(listOf(go,local,ali))
        assertEquals(listOf(Recognition.OFF,Recognition.CLOUD),d.recognitionModes(false,false))
        assertEquals(listOf(TaskPreset.SUBTITLES,TaskPreset.CLOUD),d.presets(d.recognitionModes(false,false)))
        assertEquals(TaskPreset.entries,d.presets(d.recognitionModes(true,false)))
        val personal = ServiceDirectory(listOf(go))
        assertEquals(listOf(TaskPreset.SUBTITLES,TaskPreset.MIXED),personal.presets(personal.recognitionModes(true,true)))
        assertFalse(Recognition.CLOUD in personal.recognitionModes(true,false))
        assertTrue(personal.voices.isEmpty())
    }

    @Test fun plainTextAccountsDoNotExposeGoTools() {
        val d = ServiceDirectory(listOf(local,go.copy(kind=ServiceKind.CUSTOM,endpoint="missing"),
            go.copy(id="broken",name="未填写",model="")))
        assertEquals(listOf(local),d.texts)
        assertEquals(listOf(PromptTask.TRANSLATE,PromptTask.POLISH),d.prompts)
        assertEquals(listOf(TaskPreset.SUBTITLES,TaskPreset.LOCAL),d.presets(d.recognitionModes(true,true)))
        assertFalse(AnalysisMode.GO in d.splitModes)
    }

    @Test fun missingExplicitAccountDoesNotFallBackToOtherGoAccount() {
        val d = ServiceDirectory(listOf(go,go.copy(id="gone",name="旧账号",key="")))
        val routes = TaskRoutes(go.id,go=mapOf(PromptTask.SPLIT to "gone",PromptTask.CAST to "gone"))
        val o = d.resolve(DubbingOptions(split=AnalysisMode.GO,tone=AnalysisMode.GO,routes=routes))
        assertEquals("token",o.textKey)
        assertEquals(AnalysisMode.OFF,o.split)
        assertEquals(AnalysisMode.GO,o.tone)
        assertTrue(o.account(PromptTask.CAST).key.isEmpty())
        assertEquals(listOf(go),d.go)
    }
}

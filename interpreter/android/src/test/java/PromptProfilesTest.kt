package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PromptProfilesTest {
    @Test fun oldSettingsLoadDefaults() {
        val json = JSONObject(OptionsCodec.encode(DubbingOptions()))
        json.remove("prompts")
        val options = OptionsCodec.decode(json.toString())
        for (task in PromptTask.values()) assertEquals(task.standard,options.prompt(task))
    }

    @Test fun tasksAndNamedVariantsAreIndependent() {
        val profiles = PromptTask.values().associateWith {
            PromptProfile("访谈",mapOf("访谈" to "访谈·${it.title}", "纪录片" to "旁白"))
        }
        val saved = DubbingOptions(prompts = profiles)
        val loaded = OptionsCodec.decode(OptionsCodec.encode(saved))
        assertEquals(profiles, loaded.prompts)
        for (task in PromptTask.values()) assertEquals("访谈·${task.title}",loaded.prompt(task))
        val task = PromptTask.SPLIT
        val profile = profiles.getValue(task)
        assertEquals("旁白",profile.copy(selected="纪录片").resolve(task))
        assertEquals(task.standard,profile.copy(selected="默认").resolve(task))
        assertEquals(task.alternate,profile.copy(selected=task.style).resolve(task))
        assertEquals(task.standard,profile.copy(selected="missing").resolve(task))
    }
}

package app.interpreter.bili

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class PronunciationTest {
    @Test fun cachedInterviewReadsBothMentionsWithoutChangingSubtitles() {
        val line = "甚至认为它可能与 Alzheimer's 病有关，并可能预防或保护某些类型的 Alzheimer's 病。"
        val track = Track("中文配音",longArrayOf(1524422,1535772),listOf(line),speech=listOf(line))
        assertEquals("甚至认为它可能与 阿尔茨海默病有关，并可能预防或保护某些类型的 阿尔茨海默病。",track.spoken(0))
        assertEquals(line,track.lines.first())
        assertEquals("阿尔茨海默病",pronunciation("Alzheimer’s disease",null))
    }

    @Test fun wholeWordBeforeParts() {
        val reads = JSONObject().put("O'Neil","奥尼尔").put("Smith","史密斯").put("X-ray","艾克斯光")
        assertEquals("奥尼尔、史密斯、艾克斯光",pronunciation("O’Neil、SMITH's、X-ray",reads))
    }
}

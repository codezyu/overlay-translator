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

    @Test fun percentagesInCachedScripts() {
        assertEquals("大约是百分之十",percentReading("大约是10%"))
        assertEquals("百分之九十五到百分之九十八",percentReading("95%到98%"))
        assertEquals("百分之五到百分之十",percentReading("5-10%"))
        assertEquals("负百分之零点零五",percentReading("-0.05％"))
        assertEquals("百分之一百",percentReading("100%"))
        assertEquals("百分之一百一十",percentReading("110%"))
    }

    @Test fun multiwordNamesAndOfflineFallback() {
        assertEquals("在旧金山长大",pronunciation("在San Francisco长大",JSONObject().put("San Francisco","旧金山")))
        assertEquals("旧金山公共图书馆",readEnglish("San Francisco Public Library") { null })
        assertEquals("伯克利",readEnglish("Berkeley") { if (it == "berkeley") "伯克利" else null })
        assertEquals("诶比西",readEnglish("ABC") { null })
    }

    @Test fun wholeWordBeforeParts() {
        val reads = JSONObject().put("O'Neil","奥尼尔").put("Smith","史密斯").put("X-ray","艾克斯光")
        assertEquals("奥尼尔、史密斯、艾克斯光",pronunciation("O’Neil、SMITH's、X-ray",reads))
    }
}

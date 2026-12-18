package app.interpreter.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KokoroVoicesTest {
    @Test fun officialVoiceTableHas103VoicesWithExpectedSids() {
        val voices = KokoroV1_1.voices
        assertEquals(103, voices.size)
        assertEquals((0..102).toList(), voices.map { it.sid }.sorted())
        assertEquals(45, voices.count { it.groupTitle == "中文男声" })
        assertEquals(55, voices.count { it.groupTitle == "中文女声" })
        assertEquals(3, voices.count { it.groupTitle == "英文女声" })
        assertEquals("af_maple", voices.first { it.sid == 0 }.name)
        assertEquals("zf_001", voices.first { it.sid == 3 }.name)
        assertEquals("zf_085", voices.first { it.sid == 49 }.name)
        assertEquals("zf_099", voices.first { it.sid == 57 }.name)
        assertEquals("zm_009", voices.first { it.sid == 58 }.name)
        assertEquals("zm_010", voices.first { it.sid == 59 }.name)
        assertEquals("zm_100", voices.first { it.sid == 102 }.name)
        assertTrue(voices.first { it.sid == 58 }.gender == VoiceGender.MALE)
        assertTrue(voices.first { it.sid == 3 }.gender == VoiceGender.FEMALE)
    }

    @Test fun kokoroPacksUseSeparateIdsAndDefaultToChineseMale() {
        val fp = VoicePackCatalog.byId("kokoro-v1_1")
        val int8 = VoicePackCatalog.byId("kokoro-v1_1-int8")
        assertNotNull(fp)
        assertNotNull(int8)
        assertNotEquals(fp!!.id, int8!!.id)
        assertEquals(VoicePackKind.KOKORO, fp.kind)
        assertEquals(103, fp.speakers)
        assertEquals(103, fp.voices.size)
        assertEquals("model.onnx", fp.required.first())
        assertEquals("model.int8.onnx", int8.required.first())
        assertEquals(58, fp.defaultSid())
        assertEquals(58, int8.defaultSid())

        val groups = fp.voiceGroups()
        assertEquals(listOf("中文男声", "中文女声", "英文女声"), groups.map { it.first })
        assertEquals(45, groups[0].second.size)
        assertEquals(55, groups[1].second.size)
        assertEquals(3, groups[2].second.size)
        assertEquals(58, groups[0].second.first().sid)
        assertEquals(102, groups[0].second.last().sid)
        assertEquals(3, groups[1].second.first().sid)

        val label = fp.voiceLabel(58)
        assertNotNull(label)
        assertTrue(label!!.contains("中文男声"))
        assertTrue(label.contains("zm_009"))
        assertTrue(label.contains("58"))
        assertNull(fp.voiceLabel(999))
    }

    @Test fun legacyPacksKeepNumericSpeakerBehavior() {
        val aishell = VoicePackCatalog.byId("vits-aishell3")!!
        assertTrue(aishell.voices.isEmpty())
        assertEquals(0, aishell.defaultSid())
        assertNull(aishell.voiceLabel(3))
    }
}

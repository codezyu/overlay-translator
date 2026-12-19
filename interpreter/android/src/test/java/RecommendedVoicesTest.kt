package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class RecommendedVoicesTest {
    @Test fun recommendedPacksAreFirstAndOptIn() {
        val packs = VoicePackCatalog.packs
        val expected = listOf("melo-zh-en","matcha-zh-en","matcha-zh-baker","fanchen-wnj","vits-zh-ll")
        assertEquals(expected,packs.filter { it.recommended }.map { it.id })
        assertEquals(expected,packs.take(expected.size).map { it.id })
        assertEquals(packs.size,packs.map { it.id }.distinct().size)
        for (pack in packs) assertEquals(pack.recommended,pack.displayTitle.startsWith("推荐 · "))
    }

    @Test fun matchaPacksHaveSeparateVocodersAndData() {
        val bilingual = VoicePackCatalog.byId("matcha-zh-en")!!
        val baker = VoicePackCatalog.byId("matcha-zh-baker")!!
        assertEquals("vocos-16khz-univ.onnx", bilingual.vocoder)
        assertEquals("vocos-22khz-univ.onnx", baker.vocoder)
        assertEquals("espeak-ng-data", bilingual.phonemeData)
        assertNull(baker.phonemeData)
        for (pack in listOf(bilingual,baker)) {
            assertTrue(pack.files.any { !it.archive && it.name == pack.vocoder })
            assertTrue(pack.required.contains(requireNotNull(pack.vocoder)))
        }
    }
}

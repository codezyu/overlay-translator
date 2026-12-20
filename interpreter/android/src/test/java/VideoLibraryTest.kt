package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VideoLibraryTest {
    private fun entry(part: Int) = HistoryEntry("分享 https://b23.tv/example","BV1xx000000a",
        part.toLong(),"P$part · 访谈",100,"cover$part")
    private fun saved(part: Int) = "https://www.bilibili.com/video/BV1xx000000a?p=$part" to "P$part · 访谈"

    @Test fun historyKeepsItsOrderAndOriginalLinks() {
        val rows = libraryItems(listOf(entry(10),entry(2)),null)
        assertEquals(listOf("P10","P2"),rows.map { it.part })
        assertEquals(entry(10),rows.first().history)
    }

    @Test fun favoritesUseMetadataOnlyForMatchingPart() {
        val rows = libraryItems(listOf(entry(2)),listOf(saved(10),saved(2)))
        assertEquals(listOf("P2","P10"),rows.map { it.part })
        assertEquals("访谈",rows.first().name)
        assertEquals("cover2",rows.first().history?.cover)
        assertNull(rows.last().history)
    }

    @Test fun historyAndFavoritesClearIndependently() {
        val rows = libraryItems(emptyList(),listOf(saved(2)))
        assertEquals(saved(2).first,rows.single().link)
        assertNull(rows.single().history)
        assertTrue(libraryItems(listOf(entry(2)),emptyList()).isEmpty())
    }
}

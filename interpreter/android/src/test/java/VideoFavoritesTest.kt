package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class VideoFavoritesTest {
    @Test fun resolvedPagesPreservePartsWithoutSharingParameters() {
        val clip = Clip("BV1xx000000a",1,"P2 · 访谈")
        val link = favoriteLink(clip,"分享 https://b23.tv/Example?t=17")
        assertEquals("https://www.bilibili.com/video/BV1xx000000a?p=2",link)
        assertEquals(link,favoriteLink(clip,"$link&spm_id_from=old"))
        assertNotEquals(link,favoriteLink(clip.copy(title="P1 · 访谈"),""))
    }

    @Test fun legacyTitlesUseThePageFromTheLink() {
        val clip = Clip("BV1xx000000a",2,"访谈")
        assertEquals("https://www.bilibili.com/video/BV1xx000000a?p=3",favoriteLink(clip,"BV1xx000000a?p=3&t=10"))
    }
}

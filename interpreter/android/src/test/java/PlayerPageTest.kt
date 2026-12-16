package app.interpreter.bili

import org.junit.Assert.*
import org.junit.Test

class PlayerPageTest {
    @Test fun acceptPlayerBeforeAndAfterAndroidRedirect() {
        val query = "?bvid=BV1ZG4y1p74m&cid=847839877&autoplay=0&danmaku=0"
        assertTrue(isPlayerPage("https://player.bilibili.com/player.html"+query))
        assertTrue(isPlayerPage("https://www.bilibili.com/blackboard/webplayer/mbplayer.html"+query))
    }

    @Test fun ignoreNonPlayerPages() {
        assertFalse(isPlayerPage(null))
        assertFalse(isPlayerPage("about:blank"))
        assertFalse(isPlayerPage("https://passport.bilibili.com/login"))
        assertFalse(isPlayerPage("https://www.bilibili.com/blackboard/webplayer/mbplayer.html.other"))
    }
}

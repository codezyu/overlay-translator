package app.interpreter.bili

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ReleaseLinkTest {
    @Test fun selectsLatestInterpreterIncludingPrereleases() {
        val data = JSONArray("""[
            {"tag_name":"other-4.0.0"},
            {"tag_name":"interpreter-9.0.0","draft":true},
            {"tag_name":"interpreter-0.9.9"},
            {"tag_name":"interpreter-0.25.10","prerelease":true},
            {"tag_name":"interpreter-0.25.2"}]""")
        assertEquals("https://github.com/codezyu/overlay-translator/releases/tag/interpreter-0.25.10",latestRelease(data))
    }

    @Test fun ignoresUnexpectedTagPaths() {
        assertNull(latestRelease(JSONArray("""[{"tag_name":"interpreter-9.9.9/extra"}]""")))
    }
}

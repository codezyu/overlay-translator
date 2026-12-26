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
        assertEquals("https://github.com/codezyu/overlay-translator/releases/tag/interpreter-0.25.10",latestRelease(data)?.notes)
    }

    @Test fun bothDownloadsUseTheSelectedInterpreterTag() {
        val data = JSONArray("""[{"tag_name":"interpreter-0.26.9"},
            {"tag_name":"interpreter-0.26.15","prerelease":true,"assets":[
                {"name":"other.apk","state":"uploaded"},
                {"name":"Interpreter-v4.apk","state":"uploaded"}]},
            {"tag_name":"interpreter-0.26.16","draft":true}]""")
        val release = requireNotNull(latestRelease(data))
        val root = "https://github.com/codezyu/overlay-translator/releases"
        assertTrue(release.hasApk)
        assertEquals("0.26.15",release.version)
        assertEquals("$root/tag/interpreter-0.26.15",release.notes)
        assertEquals("$root/download/interpreter-0.26.15/Interpreter-v4.apk",release.apk)
        assertEquals("https://gh-proxy.com/${release.apk}",release.accelerated)
    }

    @Test fun neverSubstitutesAnotherPackageOrOlderVersion() {
        val data = JSONArray("""[
            {"tag_name":"interpreter-0.26.15","assets":[{"name":"Interpreter-v4.apk","state":"uploaded"}]},
            {"tag_name":"interpreter-0.26.16","assets":[{"name":"Other.apk","state":"uploaded"},
                {"name":"Interpreter-v4.apk","state":"starter"}]}
        ]""")
        val release = requireNotNull(latestRelease(data))
        assertEquals("0.26.16",release.version)
        assertFalse(release.hasApk)
    }

    @Test fun ignoresUnexpectedTagPaths() {
        assertNull(latestRelease(JSONArray("""[{"tag_name":"interpreter-9.9.9/extra"}]""")))
    }
}

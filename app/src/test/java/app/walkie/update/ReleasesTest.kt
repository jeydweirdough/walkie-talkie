package app.walkie.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasesTest {
    private val json = """
        [
          {"tag_name":"v0.2.0","draft":true,"html_url":"d","assets":[{"name":"walkie-0.2.0.apk","browser_download_url":"https://x/draft.apk","size":1}]},
          {"tag_name":"v0.1.3","draft":false,"prerelease":true,"html_url":"https://gh/r/v0.1.3",
           "assets":[
             {"name":"notes.txt","browser_download_url":"https://x/notes.txt","size":5},
             {"name":"walkie-0.1.3.apk","browser_download_url":"https://x/walkie-0.1.3.apk","size":1234,"digest":"sha256:ABCDEF"}
           ]},
          {"tag_name":"v0.1.2","draft":false,"assets":[{"name":"walkie-0.1.2.apk","browser_download_url":"https://x/old.apk","size":9}]}
        ]
    """.trimIndent()

    @Test fun picksNewestNonDraftReleaseWithApk() {
        val r = Releases.parseLatest(json)!!
        assertEquals("0.1.3", r.version)
        assertEquals("https://x/walkie-0.1.3.apk", r.apkUrl)
        assertEquals(1234L, r.apkSize)
        assertEquals("abcdef", r.sha256)
        assertEquals("https://gh/r/v0.1.3", r.notesUrl)
    }

    @Test fun missingDigestIsNull() {
        val r = Releases.parseLatest("""[{"tag_name":"v1.0.0","assets":[{"name":"a.apk","browser_download_url":"u","size":1}]}]""")!!
        assertNull(r.sha256)
    }

    @Test fun noApkMeansNoUpdate() {
        assertNull(Releases.parseLatest("""[{"tag_name":"v1.0.0","assets":[{"name":"src.zip","browser_download_url":"u"}]}]"""))
        assertNull(Releases.parseLatest("[]"))
    }

    @Test fun versionComparison() {
        assertTrue(Releases.isNewer("0.1.1", "0.1.0"))
        assertTrue(Releases.isNewer("v0.2.0", "0.1.9"))
        assertTrue(Releases.isNewer("0.1.10", "0.1.9"))
        assertTrue(Releases.isNewer("1.0.0", "0.9.99"))
        assertFalse(Releases.isNewer("0.1.0", "0.1.0"))
        assertFalse(Releases.isNewer("0.1.0", "0.1.0-local"))
        assertTrue(Releases.isNewer("0.1.1", "0.1.0-local"))
        assertFalse(Releases.isNewer("0.0.9", "0.1.0"))
    }
}

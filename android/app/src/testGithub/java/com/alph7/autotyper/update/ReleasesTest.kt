package com.alph7.autotyper.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleasesTest {
    private fun release(tag: String, extra: String = "", assets: String = "") =
        """{"tag_name":"$tag"$extra,"assets":[$assets]}"""

    private fun asset(name: String, url: String) = """{"name":"$name","browser_download_url":"$url"}"""

    @Test fun parsesVersions() {
        assertEquals(listOf(3, 1, 0), parseVersion("v3.1.0"))
        assertEquals(listOf(3, 1, 0), parseVersion("3.1"))
        assertNull(parseVersion("3.1.0-rc1"))
        assertNull(parseVersion("latest"))
    }

    @Test fun comparesVersions() {
        assertTrue(isNewer(listOf(3, 0, 1), listOf(3, 0, 0)))
        assertTrue(isNewer(listOf(4, 0, 0), listOf(3, 9, 9)))
        assertFalse(isNewer(listOf(3, 0, 0), listOf(3, 0, 0)))
        assertFalse(isNewer(listOf(2, 9, 9), listOf(3, 0, 0)))
    }

    @Test fun keepsOnlyThisRepositorysAssets() {
        val json = release(
            "v3.1.0",
            assets = asset(APK_ASSET, "${DOWNLOAD_PREFIX}v3.1.0/$APK_ASSET") + "," +
                asset(SUMS_ASSET, "https://evil.example/$SUMS_ASSET"),
        )
        val parsed = parseRelease(json)!!
        assertEquals("3.1.0", parsed.label)
        assertEquals(setOf(APK_ASSET), parsed.assets.keys)
    }

    @Test fun ignoresDraftsPrereleasesAndJunk() {
        assertNull(parseRelease(release("v9.0.0", extra = ""","draft":true""")))
        assertNull(parseRelease(release("v9.0.0", extra = ""","prerelease":true""")))
        assertNull(parseRelease(release("nightly")))
        assertNull(parseRelease("not json"))
    }

    @Test fun parsesChecksums() {
        val hash = "AB".repeat(32)
        val sums = parseSums("$hash  AutoTyper.exe\n${"cd".repeat(32)} *AutoTyper.apk\ngarbage\n")
        assertEquals(hash.lowercase(), sums["AutoTyper.exe"])
        assertEquals("cd".repeat(32), sums["AutoTyper.apk"])
        assertEquals(2, sums.size)
    }
}

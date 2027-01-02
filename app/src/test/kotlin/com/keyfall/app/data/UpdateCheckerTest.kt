package com.keyfall.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class UpdateCheckerTest {
    @Test
    fun semverComparisonHandlesStandardAndPrefixedVersions() {
        assertTrue(UpdateChecker.isNewerVersion("v1.2", "1.1"))
        assertTrue(UpdateChecker.isNewerVersion("v1.10", "1.2"))
        assertTrue(UpdateChecker.isNewerVersion("v2.0.0", "1.9.5"))
        assertFalse(UpdateChecker.isNewerVersion("v1.1", "1.1"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0", "1.1"))
        assertFalse(UpdateChecker.isNewerVersion("1.1.0", "1.1"))
    }

    @Test
    fun semverComparisonHandlesPreReleaseSuffixes() {
        assertFalse(UpdateChecker.isNewerVersion("2.0.0-beta", "2.0.0"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0", "2.0.0-beta"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-beta", "1.9.9"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-rc1", "2.0.0-beta2"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0-beta2", "2.0.0-rc1"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-beta10", "2.0.0-beta2"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-beta.1", "2.0.0-beta"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0-alpha", "2.0.0-beta"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-RC1", "2.0.0-beta2"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0-rc.1", "2.0.0-rc1"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0+build5", "2.0.0"))
        assertFalse(UpdateChecker.isNewerVersion("2.0.0-1", "2.0.0-alpha"))
        assertTrue(UpdateChecker.isNewerVersion("2.0.0-alpha", "2.0.0-1"))
    }

    @Test
    fun trustedUpdateUrlAllowsOnlyHttpsGitHubHosts() {
        assertTrue(UpdateChecker.isTrustedUpdateUrl("https://github.com/0s1r1su/keyfall/releases/latest"))
        assertTrue(UpdateChecker.isTrustedUpdateUrl("https://api.github.com/repos/0s1r1su/keyfall/releases/latest"))
        assertTrue(UpdateChecker.isTrustedUpdateUrl("https://objects.githubusercontent.com/release-asset/keyfall.apk"))
        assertTrue(UpdateChecker.isTrustedUpdateUrl("https://release-assets.githubusercontent.com/release-asset/keyfall.apk"))
        assertTrue(UpdateChecker.isTrustedUpdateUrl("HTTPS://GITHUB.COM/0s1r1su/keyfall/releases/tag/v2.0"))
        assertTrue(UpdateChecker.isTrustedUpdateUrl("https://github.com:443/0s1r1su/keyfall/releases/latest"))

        assertFalse(UpdateChecker.isTrustedUpdateUrl("http://github.com/0s1r1su/keyfall/releases/latest"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://evil.com/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://github.com.evil.com/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://evilgithub.com/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://evil.com@github.com/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://github.com:8443/0s1r1su/keyfall/releases/latest"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("https://github.com\\@evil.com/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("javascript:alert(1)"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("file:///data/local/tmp/keyfall.apk"))
        assertFalse(UpdateChecker.isTrustedUpdateUrl(""))
        assertFalse(UpdateChecker.isTrustedUpdateUrl("   "))
    }

    @Test
    fun parseReleaseResponseRejectsUntrustedAssetAndHtmlUrls() {
        val body = """
            {
              "tag_name": "v2.0.0",
              "html_url": "https://evil.com/release",
              "assets": [
                {
                  "name": "keyfall-2.0.0.apk",
                  "browser_download_url": "https://github.com.evil.com/keyfall.apk"
                }
              ]
            }
        """.trimIndent()
        val info = UpdateChecker.parseReleaseResponse(body, currentVersion = "1.9.0")
        assertNotNull(info)
        assertEquals("v2.0.0", info?.latestVersion)
        assertEquals("https://github.com/0s1r1su/keyfall/releases/latest", info?.downloadUrl)
    }

    @Test
    fun readUtf8BoundedEnforcesResponseSizeLimit() {
        val exact = ByteArray(UpdateChecker.MAX_RESPONSE_BYTES) { 'a'.code.toByte() }
        val exactResult = UpdateChecker.readUtf8Bounded(ByteArrayInputStream(exact))
        assertNotNull(exactResult)
        assertEquals(UpdateChecker.MAX_RESPONSE_BYTES, exactResult?.length)

        val oversized = ByteArray(UpdateChecker.MAX_RESPONSE_BYTES + 1) { 'a'.code.toByte() }
        assertNull(UpdateChecker.readUtf8Bounded(ByteArrayInputStream(oversized)))
    }
}

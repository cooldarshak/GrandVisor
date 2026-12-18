package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test
    fun updateMetadataIsBoundedBeforeAllocationAndNeverTruncated() {
        org.junit.Assert.assertEquals("abcd",
            ReleaseAssetValidation.readBoundedUtf8("abcd".byteInputStream(), 4))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            ReleaseAssetValidation.readBoundedUtf8("abcde".byteInputStream(), 4)
        }
        org.junit.Assert.assertEquals("", ReleaseAssetValidation.readBoundedUtf8("".byteInputStream(), 4))
    }

    @Test
    fun officialAssetsBindExactTagFilenameAndHttpsPublisher() {
        val repo = "cooldarshak/GrandVisor"
        val tag = "v1.0.706"
        val name = "grandvisor-tv-1.0.706.apk"
        val url = "https://github.com/$repo/releases/download/$tag/$name"
        assertTrue(ReleaseAssetValidation.officialAssetUrl(repo, tag, name, url))
        assertFalse(ReleaseAssetValidation.officialAssetUrl(repo, tag, name, url + "?redirect=1"))
        assertFalse(ReleaseAssetValidation.officialAssetUrl(repo, tag, name, url.replace("https:", "http:")))
        assertFalse(ReleaseAssetValidation.officialAssetUrl(repo, tag, "grandvisor-tv-1.0.707.apk",
            url.replace(name, "grandvisor-tv-1.0.707.apk")))
    }

    @Test
    fun checksumManifestBindsExactlyOneOfficialReleaseApk() {
        val digest = "f".repeat(64)
        val manifest = "$digest  grandvisor-tv-1.0.706.apk\n" +
            "${"0".repeat(64)}  unrelated.apk\n"
        org.junit.Assert.assertEquals(digest,
            ReleaseAssetValidation.expectedSha256(manifest, "grandvisor-tv-1.0.706.apk"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ReleaseAssetValidation.expectedSha256(manifest, "grandvisor-tv-1.0.707.apk")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ReleaseAssetValidation.expectedSha256("invalid  grandvisor-tv-1.0.706.apk",
                "grandvisor-tv-1.0.706.apk")
        }
    }

    @Test
    fun installerResultIsBoundedAndKeepsItsOwnAppAction() {
        assertTrue(InstallStatusProtocol.uiAction("app.grandvisor").startsWith("app.grandvisor."))
        val longFailure = "No install permission " + "x".repeat(1000)
        val result = InstallStatusProtocol.failureMessage(longFailure)
        assertTrue(result.contains("No install permission"))
        assertTrue(result.length < 260)
    }

    @Test
    fun updateProgressOnlyReportsMeaningfulChangesToCompose() {
        assertTrue(UpdateProgressPolicy.shouldPublish(.01f, -1f, 0))
        assertFalse(UpdateProgressPolicy.shouldPublish(.02f, .01f, 5))
        assertTrue(UpdateProgressPolicy.shouldPublish(.06f, .01f, 5))
        assertFalse(UpdateProgressPolicy.shouldPublish(.059f, .01f, 5))
        assertTrue(UpdateProgressPolicy.shouldPublish(.02f, .01f, 250))
        assertTrue(UpdateProgressPolicy.shouldPublish(1f, .99f, 0))
        assertFalse(UpdateProgressPolicy.shouldPublish(1f, 1f, 500))
        assertFalse(UpdateProgressPolicy.shouldPublish(Float.NaN, 0f, 500))
    }

    @Test
    fun versionsCompareByNumberNotText() {
        assertTrue(Updater.isNewer("0.36", "0.35"))
        assertTrue(Updater.isNewer("0.100", "0.99"))
        assertTrue(Updater.isNewer("1.0", "0.99"))
        assertTrue(Updater.isNewer("v0.35.1".removePrefix("v"), "0.35"))
        assertFalse(Updater.isNewer("0.35", "0.35"))
        assertFalse(Updater.isNewer("0.34", "0.35"))
        // A green debug build is even; the corresponding approved release is
        // odd; a subsequent debug build can still update over that release.
        assertTrue(Updater.isNewer("1.0.1465", "1.0.1464"))
        assertTrue(Updater.isNewer("1.0.1466", "1.0.1465"))
        assertFalse(Updater.isNewer("1.0.1464", "1.0.1465"))
    }
}

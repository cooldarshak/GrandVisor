package app.grandvisor.cast

import app.grandvisor.CameraReadPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCastQualityOwnerTest {
    private data class Offer(val label: String)
    private val offers = listOf(Offer("main"), Offer("1012"))
    private fun owner(language: String = "en", init: String? = "audio", secure: Boolean = true,
                      network: Long? = 2L) = NativeCastQualityOwner(language, init, secure, network)

    @Test fun onlyTheInstalledOffersInSourceOrderCanKeepTheLoad() {
        for (secure in listOf(false, true)) {
            val current = owner(secure = secure)
            val next = owner(secure = secure)
            assertTrue(current.matches(next, offers, offers.toList()))
            assertFalse(current.matches(next, offers, listOf(offers.first(), offers.last().copy())))
            assertFalse(current.matches(next, offers, offers.reversed()))
            assertFalse(current.matches(next, offers, offers.take(1)))
            assertFalse(current.matches(next, emptyList(), emptyList()))
        }
    }

    @Test fun commentaryProtectionAndNetworkMustRemainVerified() {
        val current = owner()
        for (next in listOf(owner(language = "fr"), owner(init = "other"), owner(init = null),
            owner(secure = false), owner(network = 3L), owner(network = null))) {
            assertFalse(current.matches(next, offers, offers))
        }
        for (unknown in listOf(owner(init = null), owner(init = ""), owner(network = null))) {
            assertFalse(unknown.matches(unknown, offers, offers))
        }
    }

    @Test fun automaticRecoveryAcceptsAMeasuredIntermediateRungWithoutChangingOtherCameras() {
        val installed = mapOf("main" to (1920 to 1080), "commentary" to (960 to 540),
            "explicit" to (640 to 360), "automatic" to (480 to 270))
        val targets = mapOf("automatic" to 540)
        assertTrue(CameraReadPolicy.hasMeasuredUpgrade(480 to 270,540,listOf(640 to 360,1280 to 720)))
        assertFalse(CameraReadPolicy.hasMeasuredUpgrade(480 to 270,360,listOf(480 to 270,960 to 540)))
        val next = installed + ("automatic" to (640 to 360))
        assertTrue(CameraReadPolicy.measuredUpgradesOnly(installed,next,targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next + ("main" to (1280 to 720)),targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next + ("commentary" to (1280 to 720)),targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next + ("explicit" to (960 to 540)),targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next + ("automatic" to (1280 to 720)),targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next + ("automatic" to (320 to 360)),targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,next - "main",targets))
        assertFalse(CameraReadPolicy.measuredUpgradesOnly(installed,installed,targets))
    }
}

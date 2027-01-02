package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class TileFitTest {
    @Test fun relayCameraPriorityRequiresTheSameProgrammeAndEveryRetainedOffer() {
        val main = Any()
        val existing = Any()
        val incoming = Any()
        val activeLabels = listOf("main","existing")
        fun snapshot(labels: List<String>, sources: List<Any>, content: Long = 1L,
                     programme: String = "main", commentary: String = "en") =
            CastQualitySnapshot(content,programme,labels,labels.map { VideoQuality.AUTO },sources,commentary)
        val active = snapshot(activeLabels,listOf(main,existing))
        val target = listOf("main","incoming","existing")
        val offers = listOf(main,incoming,existing)
        assertEquals(setOf("incoming"),active.addedArchiveLabels(snapshot(target,offers),activeLabels))
        assertEquals(emptySet<String>(),active.addedArchiveLabels(snapshot(target,offers),activeLabels.reversed()))
        assertEquals(emptySet<String>(),active.addedArchiveLabels(snapshot(target,offers,content = 2L),activeLabels))
        assertEquals(emptySet<String>(),active.addedArchiveLabels(snapshot(target,offers,programme = "incoming"),activeLabels))
        assertEquals(emptySet<String>(),active.addedArchiveLabels(snapshot(target,offers,commentary = "fr"),activeLabels))
        assertEquals(emptySet<String>(),active.addedArchiveLabels(snapshot(target,listOf(main,incoming,Any())),activeLabels))
        assertEquals(setOf("incoming"),
            active.addedArchiveLabels(snapshot(listOf("main","incoming"),listOf(main,incoming)),activeLabels))
    }

    @Test fun onlyTheSameReceiverSourcePolicyCanKeepItsVerifiedFallback() {
        val owners = listOf(Any(), Any())
        val labels = listOf("main","driver")
        val choices = listOf(VideoQuality.AUTO,VideoQuality.P540)
        val sizes = mapOf("main" to (1920 to 1080), "driver" to (640 to 360))
        val first = CastQualitySnapshot(1,"main",labels,choices,owners)
        fun keep(id:Long=1, audio:String="main", sources:List<Any> = owners,
                 policy:List<VideoQuality> = choices, actual:Map<String,Pair<Int,Int>> = sizes) =
            first.retainInstalled(CastQualitySnapshot(id,audio,labels,policy,sources),sizes,actual)
        assertEquals(true,keep())
        assertEquals(false, first.retainInstalled(CastQualitySnapshot(1,"main",labels,choices,owners,"fr"),sizes,sizes))
        assertEquals(false,keep(id=2))
        assertEquals(false,keep(audio="driver"))
        assertEquals(false,keep(sources=owners.reversed()))
        assertEquals(false,keep(sources=listOf(owners.first(),Any())))
        assertEquals(false,keep(policy=listOf(VideoQuality.P1080,VideoQuality.P540)))
        assertEquals(false,keep(actual=sizes + ("driver" to (960 to 540))))
    }

    @Test fun aFixedRelayCanConsiderOnlyAnOwnedOnboardChoiceThatFitsItsCap() {
        val owners = listOf(Any(), Any())
        val labels = listOf("main", "driver")
        fun policy(main: VideoQuality, driver: VideoQuality, audio: String = "main",
                   sources: List<Any> = owners) =
            CastQualitySnapshot(1,audio,labels,listOf(main,driver),sources,"en")
        val active = policy(VideoQuality.AUTO,VideoQuality.AUTO)
        val sizes = mapOf("main" to (1920 to 1080), "driver" to (960 to 540))
        val compatible = policy(VideoQuality.AUTO,VideoQuality.P540)
        assertEquals(setOf("driver"),active.changedChoices(compatible,sizes))
        assertEquals(emptySet<String>(),active.changedChoices(active,sizes))
        assertEquals(null,active.changedChoices(compatible,emptyMap()))
        assertEquals(null,active.changedChoices(policy(VideoQuality.AUTO,VideoQuality.P360),sizes))
        assertEquals(null,active.changedChoices(policy(VideoQuality.P1080,VideoQuality.AUTO),sizes))
        assertEquals(null,active.changedChoices(policy(VideoQuality.AUTO,VideoQuality.P540,audio = "driver"),sizes))
        assertEquals(null,active.changedChoices(policy(VideoQuality.AUTO,VideoQuality.P540,sources = owners.reversed()),sizes))
    }

    @org.junit.Test fun onlyIdenticalVerifiedManualFallbackSkipsReload() {
        val sizes = mapOf("main" to (1280 to 720))
        fun skip(q:VideoQuality, proposal:Map<String,Pair<Int,Int>> = sizes) =
            sameExplicitFallback(listOf("main"),listOf(q),sizes,proposal)
        org.junit.Assert.assertTrue(skip(VideoQuality.P1080))
        org.junit.Assert.assertFalse(skip(VideoQuality.AUTO))
        org.junit.Assert.assertFalse(skip(VideoQuality.P720))
        org.junit.Assert.assertFalse(skip(VideoQuality.P1080,emptyMap()))
        org.junit.Assert.assertFalse(skip(VideoQuality.P1080,mapOf("main" to (1920 to 1080))))
    }

    @Test fun unchangedAutoProgrammeCanKeepTheInstalledManualOnboardFallbackOnlyForTheSamePolicy() {
        val labels = listOf("main", "1012")
        val choices = listOf(VideoQuality.AUTO, VideoQuality.P540)
        val sizes = mapOf("main" to (1920 to 1080), "1012" to (640 to 360))
        assertEquals(true, sameExplicitFallback(labels, choices, sizes, sizes, choices))
        assertEquals(false, sameExplicitFallback(labels, choices, sizes, sizes))
        assertEquals(false, sameExplicitFallback(labels, choices, sizes, sizes,
            listOf(VideoQuality.P1080, VideoQuality.P540)))
        assertEquals(false, sameExplicitFallback(labels, choices, sizes, sizes,
            listOf(VideoQuality.AUTO, VideoQuality.P360)))
        assertEquals(false, sameExplicitFallback(labels, choices, sizes,
            sizes + ("1012" to (960 to 540)), choices))
        assertEquals(false, sameExplicitFallback(labels, choices, sizes,
            sizes + ("main" to (1280 to 720)), choices))
    }

    @Test fun changedCapsKeepTheSameVerifiedFallbackOnlyForExplicitUpgrades() {
        val labels = listOf("main", "1012")
        val old = listOf(VideoQuality.AUTO, VideoQuality.P360)
        val next = listOf(VideoQuality.AUTO, VideoQuality.P540)
        val installed = mapOf("main" to (1920 to 1080), "1012" to (640 to 360))
        assertEquals(true, unchangedExplicitUpgrade(labels, old, next, installed, installed))
        assertEquals(false, unchangedExplicitUpgrade(labels, next, old, installed, installed))
        assertEquals(false, unchangedExplicitUpgrade(labels, old, listOf(VideoQuality.AUTO, VideoQuality.AUTO), installed, installed))
        assertEquals(false, unchangedExplicitUpgrade(labels, old, next, installed, installed + ("1012" to (960 to 540))))
        assertEquals(false, unchangedExplicitUpgrade(labels, old, next, installed, installed - "1012"))
    }

    @Test fun retryFor1012CannotBuy540pByReducingProgrammeOrAnotherOnboard() {
        val labels = listOf("main","1012","other")
        val choices = listOf(VideoQuality.AUTO, VideoQuality.P540, VideoQuality.P540)
        val playing = mapOf("main" to (1920 to 1080), "1012" to (640 to 360), "other" to (960 to 540))
        val improved = playing + ("1012" to (960 to 540))
        fun keep(next: Map<String,Pair<Int,Int>>, policy: List<VideoQuality>? = choices) =
            sameExplicitFallback(labels, choices, playing, next, policy, preserveOtherLanes = true)
        assertEquals(true, keep(improved + ("main" to (1280 to 720))))
        assertEquals(true, keep(improved + ("other" to (640 to 360))))
        assertEquals(false, keep(improved))
        assertEquals(false, keep(improved - "other"))
        assertEquals(false, keep(improved + ("main" to (0 to 0))))
        assertEquals(false, keep(improved + ("main" to (1280 to 720)), null))
        assertEquals(false, keep(improved + ("main" to (1280 to 720)),
            listOf(VideoQuality.P720, VideoQuality.P540, VideoQuality.P540)))
    }

    private val renditions = listOf(640 to 360, 1280 to 720, 1920 to 1080)

    @Test
    fun theSmallestThatFillsTheTile() {
        assertEquals(1280 * 720, pixelCeiling(renditions, 700, 400))
        assertEquals(640 * 360, pixelCeiling(renditions, 640, 360))
    }

    @Test
    fun aTileBiggerThanEverythingGetsTheLargest() {
        assertEquals(1920 * 1080, pixelCeiling(renditions, 2076, 1168))
    }

    @Test
    fun bothSidesMustFill() {
        assertEquals(1920 * 1080, pixelCeiling(renditions, 1000, 800))
    }

    @Test
    fun beforeAnySizeIsKnownNothingIsHeldBack() {
        assertEquals(1920 * 1080, pixelCeiling(renditions, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun manualQualityChoosesTheRequestedRenditionWhenAvailable() {
        assertEquals(720, highestAvailableVideoHeightAtOrBelow(renditions, 720))
        assertEquals(1080, highestAvailableVideoHeightAtOrBelow(renditions, 1080))
    }

    @Test
    fun manualQualityFallsBackToTheHighestAvailableRenditionBelowTheCap() {
        assertEquals(360, highestAvailableVideoHeightAtOrBelow(listOf(640 to 360, 1920 to 1080), 720))
        assertEquals(null, highestAvailableVideoHeightAtOrBelow(listOf(1920 to 1080), 720))
    }

    @Test
    fun aManualQualityBelowTheOnlyOfferedRenditionHasNoValidForcedHeight() {
        assertEquals(null, highestAvailableVideoHeightAtOrBelow(
            listOf(1920 to 1080), 540))
        assertEquals(540, highestAvailableVideoHeightAtOrBelow(
            listOf(960 to 540, 1920 to 1080), 720))
        org.junit.Assert.assertFalse(matchesManualQuality(540, null, 1080))
        org.junit.Assert.assertFalse(matchesManualQuality(720, 540, 1080))
        org.junit.Assert.assertTrue(matchesManualQuality(720, 540, 540))
        org.junit.Assert.assertTrue(matchesManualQuality(0, null, 1080))
    }

    @Test
    fun temporaryExclusionsRecoverTheHighestAvailableRungWithoutCrossingTheManualCap() {
        val tracks = listOf(1920 to 1080, 960 to 540, 640 to 360, 960 to 540, 480 to 270)
        val until = listOf(0L, 500L, 0L, 900L, 0L)
        fun choose(time: Long, cap: Int = 540) = highestEligibleVideoHeight(tracks, cap) { until[it] > time }
        assertEquals(360, choose(499))
        assertEquals(540, choose(500))
        assertEquals(540, choose(900))
        assertEquals(270, choose(900, 270))
        assertEquals(null, highestEligibleVideoHeight(tracks, 540) { true })
    }

    @Test
    fun aFeedAloneHasTheWholeConnection() {
        assertEquals(listOf(1f), bandwidthShares(listOf(1920f * 1080f)))
    }

    @Test
    fun equalTilesShareEqually() {
        assertEquals(listOf(0.25f, 0.25f, 0.25f, 0.25f), bandwidthShares(List(4) { 960f * 540f }))
    }

    @Test
    fun theBigTileGetsTheMostAndSmallOnesKeepAFloor() {
        val shares = bandwidthShares(listOf(1600f * 900f, 100f * 56f, 100f * 56f, 100f * 56f))
        assertEquals(0.7f, shares[0], 0.001f)
        assertEquals(0.1f, shares[1], 0.001f)
        assertEquals(1f, shares.sum(), 0.000001f)
    }

    @Test
    fun finiteAllocationWithMoreThanTenTilesAndInvalidCanvas() {
        val shares = bandwidthShares(List(24) { if (it == 0) Float.MAX_VALUE else 1f })
        assertEquals(1f, shares.sum(), 0.000001f)
        shares.forEach { assertEquals(1f / 24f, it, 0.000001f) }
        val invalid = bandwidthShares(listOf(Float.NaN, -1f, Float.POSITIVE_INFINITY, 0f))
        assertEquals(listOf(.25f, .25f, .25f, .25f), invalid)
        assertEquals(emptyList<Float>(), bandwidthShares(emptyList()))
    }

    @Test
    fun tilesWithNoSizeYetSplitEvenly() {
        assertEquals(listOf(0.5f, 0.5f), bandwidthShares(listOf(0f, 0f)))
    }
}

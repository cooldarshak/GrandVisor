package app.grandvisor
import org.junit.Assert.*
import org.junit.Test
class HudPanelEligibilityTest {
    @Test fun timingOnlyOwnershipDoesNotRequireAccessToTheClearVideoGraph() {
        for(bits in 0..31) {
            fun flag(mask:Int) = bits and mask != 0
            assertEquals(bits == 3,ordinaryTimingHud(flag(1),flag(2),flag(4),flag(8),flag(16)))
        }
    }

    @Test fun rawAdmitsSupportedFractionalPaintersButNotInteractiveOverlaps(){
        for(alpha in listOf(-.1f,1.1f,Float.NaN,Float.POSITIVE_INFINITY))
            assertEquals(HudRawIneligibility.ALPHA,hudRawIneligibility(alpha,false))
        assertEquals(HudRawIneligibility.INTERACTIVE,hudRawIneligibility(1f,true))
        for(alpha in listOf(0f,.25f,.9f,1f))assertEquals(HudRawIneligibility.NONE,hudRawIneligibility(alpha,false))
    }

    @org.junit.Test fun ordinaryOverlayOwnershipExcludesOtherConsumers() {
        var accepted=0
        for(mode in OverlayRendererMode.values()) for(bits in 0..63) {
            fun enabled(mask:Int)=(bits and mask)!=0
            val active=ordinaryHudEligible(enabled(1),mode,enabled(2),enabled(4),enabled(8),enabled(16),enabled(32))
            org.junit.Assert.assertEquals(mode==OverlayRendererMode.GLES && bits==1,active)
            if(active)accepted++
        }
        org.junit.Assert.assertEquals(1,accepted)
    }
}

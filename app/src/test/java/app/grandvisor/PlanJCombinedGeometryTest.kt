package app.grandvisor
import org.junit.Assert.*
import org.junit.Test
class PlanJCombinedGeometryTest {
    @Test fun boundedCropPreservesPanelOffsets(){
        val panels=listOf(PlanJRect(900f,0f,400f,400f),PlanJRect(900f,400f,400f,400f))
        assertEquals(PlanJCombinedGeometry(900,0,400,800),planJCombinedGeometry(panels,listOf(PlanJRect(0f,0f,900f,800f)),1300f,800f,320000L))
        assertNull(planJCombinedGeometry(panels,emptyList(),1300f,800f,319999L))
        assertNull(planJCombinedGeometry(panels,listOf(PlanJRect(899f,0f,2f,800f)),1300f,800f,320000L))
    }
    @Test fun refusesOverlapAndClipping(){
        val a=PlanJRect(0f,0f,100f,100f)
        assertNull(planJCombinedGeometry(listOf(a,a),emptyList(),200f,200f,100000L))
        assertNull(planJCombinedGeometry(listOf(a.copy(x=-1f)),emptyList(),200f,200f,100000L))
        assertEquals(PlanJCombinedGeometry(0,0,100,100),planJCombinedGeometry(listOf(a),emptyList(),200f,200f,100000L))
    }

    @org.junit.Test fun individualPanelRequiresFiniteUnclippedGeometry(){
        org.junit.Assert.assertTrue(planJPanelFits(PlanJRect(0f,0f,100f,100f),200f,200f,10000L))
        org.junit.Assert.assertFalse(planJPanelFits(PlanJRect(-.1f,0f,100f,100f),200f,200f,20000L))
        org.junit.Assert.assertFalse(planJPanelFits(PlanJRect(100.1f,0f,100f,100f),200f,200f,20000L))
        org.junit.Assert.assertFalse(planJPanelFits(PlanJRect(0f,0f,100.1f,100f),200f,200f,10000L))
        org.junit.Assert.assertFalse(planJPanelFits(PlanJRect(0f,0f,Float.NaN,100f),200f,200f,10000L))
        org.junit.Assert.assertFalse(planJPanelFits(PlanJRect(0f,0f,100f,100f),Float.POSITIVE_INFINITY,200f,10000L))
    }
}

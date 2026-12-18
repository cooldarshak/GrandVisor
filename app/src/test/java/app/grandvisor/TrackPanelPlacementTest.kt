package app.grandvisor

import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackPanelPlacementTest {
    private val outline = floatArrayOf(0f, 0f, 80f, 15f, 100f, 90f, 20f, 50f)
    private val density = Density(2f, 1.2f)

    @Test fun everyCornerUsesActualTrackBounds() {
        for (screen in listOf(Area(0f, 0f, 1280f, 600f), Area(0f, 0f, 600f, 1280f)))
            for (turn in listOf(0f, 45f, 90f, 180f, 270f))
                for (label in listOf(8f, 16f, 24f))
                    for (size in listOf(200f, 450f, 1800f))
                        for (right in listOf(false, true))
                            for (bottom in listOf(false, true)) {
                                val panel = Area(if (right) 9999f else -9999f,
                                    if (bottom) 9999f else -9999f, size, size * .8f)
                                val placed = fitTrackPanelInside(panel, screen, outline, density, label, turn)
                                val track = MapFit.published(outline, placed.w, placed.h,
                                    exteriorMapMargin(density, placed.w, placed.h, label), turn)!!.bounds(outline)
                                assertEquals(if (right) screen.w else 0f,
                                    placed.x + if (right) track.right else track.left, .02f)
                                assertEquals(if (bottom) screen.h else 0f,
                                    placed.y + if (bottom) track.bottom else track.top, .02f)
                                val control = mapControlCenter(placed.x + track.right,
                                    placed.y + track.top, screen.w, screen.h, 88f)
                                assertTrue(control.x in 44f..(screen.w-44f))
                                assertTrue(control.y in 44f..(screen.h-44f))
                                assertEquals(placed, fitTrackPanelInside(placed, screen, outline, density, label, turn))
                            }
    }

    @Test fun unavailableGeometryUsesConservativeBounds() {
        val screen = Area(0f, 0f, 600f, 1280f)
        val panel = Area(-100f, 2000f, 200f, 300f)
        assertEquals(Layouts.fitMapInside(panel, screen),
            fitTrackPanelInside(panel, screen, floatArrayOf(), density, 12f, 0f))
    }
}

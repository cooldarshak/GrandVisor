package app.grandvisor

import app.grandvisor.scene.VideoWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewerPainterProjectionTest {
    @Test fun matchesSubmittedIdentityAndKeepsFirstPainterIndex() {
        val old = VideoWindow(7, 0, 0f, 0f, 100f, 50f, 1f)
        val replacement = old.copy(source = 1, z = 2f)
        val projection = ViewerPainterProjection(listOf(old, replacement, old), listOf("old", "new"))

        assertEquals(old, projection.window(7, "old"))
        assertEquals(0, projection.index(7, "old"))
        assertEquals(replacement, projection.window(7, "new"))
        assertEquals(1, projection.index(7, "new"))
        assertNull(projection.window(7, "other"))
        assertNull(projection.window(8, "old"))
    }

    @Test fun missingOrInvalidSourceDoesNotMatchARequestedCamera() {
        val window = VideoWindow(7, 4, 0f, 0f, 100f, 50f, 0f)
        assertNull(ViewerPainterProjection(listOf(window), listOf("camera")).window(7, "camera"))
        assertNull(ViewerPainterProjection(null, listOf("camera")).window(7, "camera"))
        assertNull(ViewerPainterProjection(listOf(window), null).window(7, "camera"))
    }
}

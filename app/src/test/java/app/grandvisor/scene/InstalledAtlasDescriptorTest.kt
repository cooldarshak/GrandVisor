package app.grandvisor.scene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class InstalledAtlasDescriptorTest {
    @Test fun composedReplayKeepsAuthorityAcrossOneManyOneButRejectsStaleBindings() {
        val host = Any()
        val main = listOf("main")
        val both = main + "onboard"
        for (labels in listOf(main,both,main)) {
            val installed = atlas(host, labels)
            assertTrue(installed.ownsReplay(host,labels))
            assertFalse(installed.ownsReplay(Any(),labels))
            assertFalse(installed.ownsReplay(host,null))
            assertFalse(installed.ownsReplay(host,if (labels == main) both else both.reversed()))
        }
        assertFalse(atlas(host,emptyList()).ownsReplay(host,emptyList()))
    }

    @Test fun sameOwnerReplacementIsVisibleEvenWhenEncodedDimensionsMatch() {
        val host = Any()
        val old = atlas(host, listOf("main", "onboard"))
        val replacement = atlas(host, listOf("onboard", "main"))
        val windows = listOf(VideoWindow(1, 0, 0f, 0f, 100f, 100f, 0f))
        val before = old.scene(100f, 100f, windows)
        val after = replacement.scene(100f, 100f, windows)

        assertSame(old.owner, replacement.owner)
        assertTrue(replacement.generation > old.generation)
        assertFalse(before == after)
        assertFalse(before.sameEncodedAtlasAs(after))
        assertEquals(1, replacement.sourceLabels.indexOf("main"))
        assertEquals(after.atlasGeneration, after.copy(width = 120f).atlasGeneration)
    }

    @Test fun installedDescriptorRetainsOrderedLabelsAndExactCrops() {
        val labels = mutableListOf("main", "onboard")
        val crops = mutableListOf(VideoSourceRect(8, 4, 956, 536), VideoSourceRect(976, 0, 960, 540))
        val installed = atlas(Any(), labels, crops)
        labels.reverse()
        crops.clear()

        assertEquals(listOf("main", "onboard"), installed.sourceLabels)
        assertEquals(VideoSourceRect(8, 4, 956, 536), installed.sourceRects.first())
        assertEquals(1952, installed.codedWidth)
        assertEquals(1936, installed.displayWidth)
        val scene = installed.scene(100f, 100f, emptyList())
        assertEquals(installed.sourceRects, scene.sourceRects)
        assertEquals(installed.generation, scene.atlasGeneration)
        assertEquals(50.0, scene.sourceFrameRate, 0.0)
    }

    @Test fun allFeedCountTransitionsKeepOrderedSourceIdentityAndValidCrops() {
        val owner = Any()
        fun descriptor(labels: List<String>): InstalledAtlasDescriptor {
            val rects = labels.indices.map { VideoSourceRect(it * 320, 0, 320, 180) }
            return InstalledAtlasDescriptor(owner, labels, labels.size * 320, 180,
                labels.size * 320, 184, labels.size, 320, 184, 320, 180, rects, 50.0)
        }
        for (beforeCount in 1..8) for (afterCount in 1..8) {
            val before = descriptor((0 until beforeCount).map { "feed-$it" })
            val afterLabels = (0 until afterCount).map { "feed-$it" }.reversed()
            val after = descriptor(afterLabels)
            val windows = afterLabels.sorted().mapIndexed { id, label ->
                VideoWindow(id, after.sourceLabels.indexOf(label), id * 40f, 0f, 40f, 30f, id.toFloat())
            }
            val scene = after.scene(320f, 180f, windows)
            assertFalse(before.scene(320f, 180f, emptyList()).sameEncodedAtlasAs(scene))
            val quads = scene.quads()
            assertEquals(afterCount, quads.size)
            windows.zip(quads).forEach { (window, quad) ->
                assertEquals(window.id, quad.id)
                assertEquals(afterLabels.sorted()[window.id], after.sourceLabels[window.source])
                val crop = after.sourceRects[window.source]
                val u = quad.texture.filterIndexed { index, _ -> index % 2 == 0 }
                assertTrue(u.all { it >= crop.x.toFloat() / scene.atlasWidth &&
                    it <= (crop.x + crop.width).toFloat() / scene.atlasWidth })
            }
        }
    }

    @Test fun changingSelectionRetainsBothCamerasAndTheirSlotsUntilReplacementIsInstalled() {
        val descriptor = atlas(Any(), listOf("main", "driver"))
        val windows = listOf(VideoWindow(1, 0, 0f, 0f, 320f, 180f, 0f),
            VideoWindow(2, 1, 320f, 0f, 160f, 90f, 1f))
        val playing = descriptor.scene(480f, 240f, windows)
        val partial = descriptor.scene(480f, 240f, listOf(windows.first().copy(width = 180f)))
        assertEquals(playing, partial.duringSelection(playing, selectionMatches = false, inPip = false))
        assertEquals(partial, partial.duringSelection(playing, selectionMatches = true, inPip = false))
        assertEquals(partial, partial.duringSelection(playing, selectionMatches = false, inPip = true))
        val rotated = partial.copy(width = 240f, height = 480f)
            .duringSelection(playing, selectionMatches = false, inPip = false)
        assertEquals(windows.map { it.source }, rotated.windows.map { it.source })
        assertEquals(180f, rotated.windows.first().y, 0f)
        assertEquals(160f, rotated.windows.first().width, 0f)
        val replaced = atlas(Any(), listOf("other", "main")).scene(480f, 240f, windows)
        assertEquals(replaced, replaced.duringSelection(playing, selectionMatches = false, inPip = false))
    }

    private fun atlas(owner: Any, labels: List<String>, crops: List<VideoSourceRect> = emptyList()) =
        InstalledAtlasDescriptor(owner, labels, 1936, 540, 1952, 544, 2,
            976, 544, 960, 540, crops, 50.0)
}

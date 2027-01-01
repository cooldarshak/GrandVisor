package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoSourceRect
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.async

class CastSceneTransitionPolicyTest {
    private fun scene(width: Int, height: Int) = VideoScene(1920f, 1080f,
        width, height, 2, listOf(
            VideoWindow(11, 0, 0f, 0f, 1280f, 720f, 0f),
            VideoWindow(12, 1, 1280f, 0f, 640f, 360f, 1f)),
        1, 960, 540, 960, 540,
        listOf(
            VideoSourceRect(0, 0, 960, 540),
            VideoSourceRect(0, 540, 960, 540)))
    @Test fun sourceSizesBelongToCommittedLanesEvenWithoutGeometry() {
        val labels = listOf("main", "onboard")
        val sizes = linkedMapOf("onboard" to (960 to 540), "main" to (1920 to 1080))
        val committed = castPublishedSourceSizes(labels, sizes) { error("No geometry fallback expected") }
        assertEquals(labels, committed.keys.toList())
        sizes.clear()
        assertEquals(1920 to 1080, committed["main"])
        assertEquals(960 to 540, committed["onboard"])
        assertEquals(committed, castPublishedSourceSizes(labels, emptyMap()) { committed })
        for (bad in listOf(mapOf("main" to (1920 to 1080)),
            mapOf("main" to (1920 to 1080), "other" to (960 to 540)),
            mapOf("main" to (1920 to 1080), "onboard" to (0 to 540)))) {
            assertTrue(castPublishedSourceSizes(labels, bad) { committed }.isEmpty())
        }
        assertTrue(castPublishedSourceSizes(listOf("main", "main"), committed) { committed }.isEmpty())
    }

    @Test fun cropReceiptsUseSourceOrderAndRejectUnboundedArrays() {
        val model = scene(1920, 2160)
        val moved = model.copy(windows = model.windows.reversed(),
            sourceRects = listOf(VideoSourceRect(0, 0, 1920, 1080), VideoSourceRect(0, 1080, 960, 540)))
        assertEquals("[[1920,1080],[960,540]]", CastSceneProtocol.sourceCrops(moved).toString())
        assertEquals("[[960,540],[960,540]]", CastSceneProtocol.sourceCrops(moved.copy(sourceRects = emptyList())).toString())
        val encoded = CastSceneProtocol.encode(moved)
        encoded.getJSONArray("sourceRects").put(org.json.JSONObject.NULL)
        assertThrows(IllegalArgumentException::class.java) { CastSceneProtocol.decode(encoded) }
    }

    @Test fun acceptsNewPictureAndCropsForTheSameAuthorizedFeeds() {
        val prior = scene(1920, 2160)
        val next = prior.copy(atlasWidth = 1920, atlasHeight = 1080,
            sourceRects = listOf(
                VideoSourceRect(0, 0, 960, 540),
                VideoSourceRect(960, 0, 960, 540)))
        assertTrue(CastSceneTransitionPolicy.valid(prior, next, false))
        assertTrue(CastSceneTransitionPolicy.valid(prior, next.copy(
            atlasWidth = prior.atlasWidth, atlasHeight = prior.atlasHeight,
            sourceRects = prior.sourceRects), false) == false)
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.valid(prior, next, true)
        }
    }

    @Test fun archiveLayoutCanMoveWindowsButCannotReassignBufferedPixels() {
        val installed = scene(1920, 1080)
        val moved = installed.copy(windows = installed.windows.map { it.copy(width = it.width * 0.9f) })
        val swapped = installed.copy(sourceRects = installed.sourceRects.reversed())
        val resized = installed.copy(sourceRects = listOf(installed.sourceRects.first(),
            VideoSourceRect(0, 540, 640, 360)))
        for (container in listOf("application/x-mpegURL", "application/vnd.apple.mpegurl")) {
            assertFalse(CastSceneTransitionPolicy.valid(installed, moved, false, container))
            for (candidate in listOf(swapped, resized)) {
                assertThrows(IllegalArgumentException::class.java) {
                    CastSceneTransitionPolicy.valid(installed, candidate, false, container)
                }
            }
        }
        assertTrue(CastSceneTransitionPolicy.valid(installed, resized, false, "application/dash+xml"))
    }

    @Test fun refusesFeedSwapOrChangedDecoderCountWithoutNewPlay() {
        val original = scene(1920, 2160)
        val swap = original.copy(windows = original.windows.map {
            it.copy(source = 1 - it.source)
        })
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.valid(original, swap, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.valid(original, original.copy(
                sources = 1, windows = original.windows.take(1)), false)
        }
    }

    @Test fun allowsWindowResizeWithoutReloadingEncodedPicture() {
        val original = scene(1920, 2160)
        val next = original.copy(windows = original.windows.map {
            it.copy(width = it.width * 0.9f)
        })
        assertFalse(CastSceneTransitionPolicy.valid(original, next, true))
    }

    @Test fun newDirectorLoadsRequireOneVisibleWindowPerSource() {
        val all = scene(1920, 2160)
        CastSceneTransitionPolicy.requireDirectorLoad(all)
        CastSceneTransitionPolicy.requireDirectorLoad(all.copy(windows = all.windows.reversed()))
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireDirectorLoad(all.copy(windows = all.windows.take(1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireDirectorLoad(all.copy(windows = all.windows.map { it.copy(source = 0) }))
        }
    }

    @Test fun retainedLayoutHidesAndRestoresOnlyInstalledWindowsWithTheProgrammeVisible() {
        val installed = scene(1920, 2160)
        val programme = installed.windows.first()
        val hidden = installed.copy(windows = listOf(programme))
        CastSceneTransitionPolicy.requireRetained(installed, hidden, installed, programme.source)
        CastSceneTransitionPolicy.requireRetained(hidden, installed, installed, programme.source)

        val unknownWindow = installed.windows.last().copy(id = 13)
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireRetained(hidden, hidden.copy(windows = listOf(programme, unknownWindow)),
                installed, programme.source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireRetained(installed, hidden.copy(windows = listOf(installed.windows.last())),
                installed, programme.source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireRetained(hidden, hidden.copy(atlasWidth = hidden.atlasWidth + 2),
                installed, programme.source)
        }
    }
}

class BakedQualityTransitionPolicyTest {
    @Test fun retirementWakeOnlyAdmitsTheCurrentOwnerAfterTheInventoryClears() = kotlinx.coroutines.runBlocking {
        val ownerChanges = kotlinx.coroutines.flow.MutableStateFlow(true to false)
        val wake = kotlinx.coroutines.flow.MutableStateFlow(0L)
        var sameOwner = true
        var pending = true
        suspend fun await() = awaitCastQualityAdmission(ownerChanges,wake,{ sameOwner },{ pending })

        val retired = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { await() }
        wake.value++
        kotlinx.coroutines.yield()
        assertFalse(retired.isCompleted)
        pending = false
        wake.value++
        kotlinx.coroutines.withTimeout(1_000L) { assertTrue(retired.await()) }

        pending = true
        val replaced = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { await() }
        sameOwner = false
        ownerChanges.value = false to true
        kotlinx.coroutines.withTimeout(1_000L) { assertFalse(replaced.await()) }
    }

    @Test fun waitsForReplacementArchiveAndItsOwnReadyDecoder() {
        val previous = Any()
        val installed = Any()
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, previous, false, true, 1, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, null, false, true, 1, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, installed, true, true, 1, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, installed, false, false, 1, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, installed, false, true, 0, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, installed, false, true, 2, true))
        assertFalse(BakedQualityTransitionPolicy.canRestart(previous, installed, false, true, 1, false))
        assertTrue(BakedQualityTransitionPolicy.canRestart(previous, installed, false, true, 1, true))
    }
}

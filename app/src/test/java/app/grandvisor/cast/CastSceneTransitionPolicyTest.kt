package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoSourceRect
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.*
import org.junit.Test

class CastSceneTransitionPolicyTest {
    private fun scene(width: Int, height: Int) = VideoScene(1920f, 1080f,
        width, height, 2, listOf(
            VideoWindow(11, 0, 0f, 0f, 1280f, 720f, 0f),
            VideoWindow(12, 1, 1280f, 0f, 640f, 360f, 1f)),
        1, 960, 540, 960, 540,
        listOf(
            VideoSourceRect(0, 0, 960, 540),
            VideoSourceRect(0, 540, 960, 540)))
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

    @Test fun maskedReceiverRequiresCompleteIdentityAndVisibleProgramme() {
        val all = scene(1920,2160)
        val base = all.copy(windows = all.windows.take(1))
        CastSceneTransitionPolicy.requireMask(all,base,0)
        assertThrows(IllegalArgumentException::class.java) { CastSceneTransitionPolicy.requireMask(all,base,1) }
        assertThrows(IllegalArgumentException::class.java) { CastSceneTransitionPolicy.requireMask(base,base,0) }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireMask(all,base.copy(windows=listOf(base.windows.first().copy(id=34))),0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CastSceneTransitionPolicy.requireMask(all,base.copy(atlasHeight=1080),0)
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

package app.grandvisor.scene

import org.junit.Assert.*
import org.junit.Test

class SceneGraphicsOwnersTest {
    @Test fun cycleSnapshotSeparatesPendingGraphicsFromFailedRelease() {
        val owners=SceneGraphicsOwners()
        val id=owners.newId()
        owners.record(id,SceneGraphicsOwners.Owner("GL",1,1,1,1,1,256,128,256,128))
        owners.beginRetirement(id)
        val pending=owners.cycleCounters()
        owners.remove(id,failedSteps=2)
        val after=owners.cycleCounters()
        assertEquals(1L,pending.getValue("graphicsPending"))
        assertEquals(1L,pending.getValue("decoderTextures"))
        assertEquals(0L,after.getValue("graphicsPending"))
        assertEquals(0L,after.getValue("decoderTextures"))
        assertEquals(1L,after.getValue("graphicsFailures"))
    }


    @Test fun controllerBufferDoesNotChangeAtlasOrVisibleOutputGeometry() {
        assertEquals(LocalPreviewBufferPolicy.Size(16, 16), LocalPreviewBufferPolicy.size(2316, 1080, true))
        assertEquals(LocalPreviewBufferPolicy.Size(2316, 1080), LocalPreviewBufferPolicy.size(2316, 1080, false))
        assertNull(LocalPreviewBufferPolicy.size(0, 1080, false))
        val owners = SceneGraphicsOwners()
        val id = owners.newId()
        val state = SceneGraphicsOwners.Owner("TextureView", 1, 1, 1, 1, 1, 3840, 1088, 2316, 1080,
            localBufferWidth = 16, localBufferHeight = 16)
        owners.record(id, state)
        assertTrue(owners.fields().contains("sceneObservedLocalBufferPixels=256"))
        assertTrue(owners.fields().contains("sceneOutputPixels=2501280"))
        assertTrue(owners.fields().contains("sceneGraphicsBytes=NOT_MEASURED"))
        owners.record(id, state.copy(localBufferWidth = 2316, localBufferHeight = 1080))
        assertTrue(owners.fields().contains("sceneObservedLocalBufferPixels=2501280"))
    }

    @Test fun lifetimeEventsReportOnlyTransitionsAndReleaseExactlyOnce() {
        val events = mutableListOf<Triple<Long, SceneGraphicsOwners.Owner?, SceneGraphicsOwners.Owner?>>()
        val owners = SceneGraphicsOwners { id, before, after -> events.add(Triple(id, before, after)) }
        val id = owners.newId()
        val state = SceneGraphicsOwners.Owner("TextureView", 1, 1, 1, 1, 1, 1920, 2176, 2316, 1080)
        owners.record(id, state)
        owners.record(id, state)
        owners.record(id, state.copy(readinessEpoch = 2))
        owners.remove(id)
        owners.remove(id)
        assertEquals(3, events.size)
        assertNull(events.first().second)
        assertEquals(2L, events[1].third!!.readinessEpoch)
        assertNull(events.last().third)
    }

    @Test fun failedRetirementIsNotReportedAsVerifiedDriverRelease() {
        val owners = SceneGraphicsOwners()
        val id = owners.newId()
        owners.record(id, SceneGraphicsOwners.Owner("TextureView", 1, 1, 1, 1, 1, 1920, 2176, 1920, 1080))
        owners.remove(id, 2)
        assertTrue(owners.snapshot().isEmpty())
        assertTrue(owners.fields().contains("sceneUnverifiedRetirements=1"))
        assertTrue(owners.fields().contains("sceneFailedRetirementSteps=2"))
        assertTrue(owners.fields().contains("sceneGraphicsBytes=NOT_MEASURED"))
    }

    @Test fun privateDisplayRemainsCountedUntilDrainAcknowledgesRetirement() {
        val owners = SceneGraphicsOwners()
        val id = owners.newId()
        owners.record(id, SceneGraphicsOwners.Owner("Private", 0, 0, 0, 1, 0, 0, 0, 1920, 1080,
            virtualDisplays = 1, imageReaders = 1))
        owners.beginRetirement(id)
        owners.beginRetirement(id)
        assertTrue(owners.fields().contains("scenePendingRetirements=1"))
        assertTrue(owners.fields().contains("sceneVirtualDisplays=1"))
        assertTrue(owners.fields().contains("sceneImageReaders=1"))
        owners.remove(id)
        assertTrue(owners.fields().contains("scenePendingRetirements=0"))
        assertTrue(owners.snapshot().isEmpty())
    }

    @Test fun congestionRestartWaitsForAllOwnersAndRejectsFailedRetirement() {
        val owners = SceneGraphicsOwners()
        val id = owners.newId()
        val state = SceneGraphicsOwners.Owner("Private", 0, 0, 0, 1, 0, 0, 0, 1920, 1080,
            virtualDisplays = 1, imageReaders = 1)
        owners.record(id, state)
        val checkpoint = owners.retirementCheckpoint()
        owners.beginRetirement(id)
        assertFalse(owners.retiredSince(checkpoint))
        owners.remove(id)
        assertTrue(owners.retiredSince(checkpoint))
        val late = owners.newId()
        owners.record(late, state)
        assertFalse(owners.retiredSince(checkpoint))
        owners.remove(late, 1)
        assertFalse(owners.retiredSince(checkpoint))
    }

    @Test fun queueSurvivesTextureRetirementAndEncoderIsDistinct() {
        val owners = SceneGraphicsOwners()
        val queue = owners.newId()
        val encoder = owners.newId()
        val state = SceneGraphicsOwners.Owner("CastInput", 1, 1, 0, 0, 0, 0, 0, 0, 0,
            captureTextures = 1, captureQueues = 1, captureWidth = 1280, captureHeight = 720)
        owners.record(queue, state)
        owners.record(encoder, state.copy(backend = "Encoder", windows = 1,
            captureTextures = 0, captureQueues = 0, encoderInputs = 1))
        owners.record(queue, state.copy(captureTextures = 0))
        assertEquals(2, owners.snapshot().size)
        assertTrue(owners.fields().contains("sceneCaptureQueues=1"))
        assertTrue(owners.fields().contains("sceneEncoderInputs=1"))
        owners.record(queue, state.copy(captureTextures = 0, captureQueues = 0))
        assertEquals(setOf(encoder), owners.snapshot().keys)
        owners.remove(encoder)
        assertTrue(owners.snapshot().isEmpty())
    }

    @Test fun independentLatchAccountsTwoContextsButOneDecoderTexture() {
        val owners = SceneGraphicsOwners()
        val id = owners.newId()
        val scene = SceneGraphicsOwners.Owner("SecureSurfaceView", 1, 1, 2, 1, 1, 3840, 1088, 1920, 1080)
        owners.record(id, scene)
        assertTrue(owners.fields().contains("sceneEglContexts=2"))
        assertTrue(owners.fields().contains("sceneDecoderTextures=1"))
        owners.record(id, scene.copy(contexts = 0, windows = 0, decoderTextures = 0))
        assertTrue(owners.snapshot().isEmpty())
        assertTrue(owners.fields().contains("scenePeakEglContexts=2"))
    }

    @Test fun replacedOwnerIsNotCountedTwiceAndRetiredOwnerIsRemoved() {
        val owners = SceneGraphicsOwners()
        val a = owners.newId()
        val b = owners.newId()
        val scene = SceneGraphicsOwners.Owner("TextureView", 1, 2, 1, 1, 1, 1920, 1088, 1920, 1080)
        owners.record(a, scene)
        owners.record(a, scene.copy(readinessEpoch = 3, atlasWidth = 3840))
        owners.record(b, scene.copy(backend = "SurfaceView", surfaceEpoch = 2))
        assertEquals(2, owners.snapshot().size)
        assertEquals(2, owners.snapshot().values.sumOf { it.decoderTextures })
        assertEquals(3840L * 1088L + 1920L * 1088L, owners.snapshot().values.sumOf { it.atlasPixels })
        owners.remove(a)
        assertEquals(setOf(b), owners.snapshot().keys)
        assertTrue(owners.fields().contains("sceneGraphicsBytes=NOT_MEASURED"))
        owners.record(b, scene.copy(contexts = 0, windows = 0, decoderTextures = 0))
        assertTrue(owners.snapshot().isEmpty())
        assertTrue(owners.fields().contains("sceneGraphicsDetail=NONE"))
        assertTrue(owners.fields().contains("scenePeakOwners=2"))
        assertTrue(owners.fields().contains("scenePeakEglContexts=2"))
        assertTrue(owners.fields().contains("scenePeakDecoderTextures=2"))
        assertTrue(owners.fields().contains("scenePeakScope=PROCESS_LIFETIME"))
    }
    @Test fun castRestartIgnoresIndependentDisplayButRejectsLateConflictingGraph() {
        val owners = SceneGraphicsOwners()
        val group = owners.newId()
        val independent = owners.newId()
        val cast = owners.newId()
        val display = SceneGraphicsOwners.Owner("IndependentDisplay", 1, 1, 1, 1, 0, 0, 0, 1920, 1080)
        owners.record(independent, display)
        owners.record(cast, display.copy(backend = "BakedPrivateDisplay", castGroup = group))
        val checkpoint = owners.castRetirementCheckpoint(group)
        owners.beginRetirement(cast)
        assertFalse(owners.castRetiredSince(checkpoint))
        owners.remove(cast)
        assertTrue(owners.castRetiredSince(checkpoint))
        val late = owners.newId()
        owners.record(late, display.copy(backend = "LATCH_RETIRING", decoderTextures = 1))
        assertFalse(owners.castRetiredSince(checkpoint))
        owners.remove(late, 1)
        assertFalse(owners.castRetiredSince(checkpoint))
    }
}

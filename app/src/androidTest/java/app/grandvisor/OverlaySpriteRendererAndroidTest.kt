package app.grandvisor

import android.opengl.GLES20 as GL
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class OverlaySpriteRendererAndroidTest {
    private fun sprite() = OverlaySpriteAsset(16, 16, Density(1f), LayoutDirection.Ltr) {
        drawRect(Color.Red)
        drawCircle(Color.Blue, 3f, Offset(8f, 8f))
    }
    @Test fun poseSlotsNeverOverwritePendingFramesOrDeltaAndReleaseOnTrim() {
        val asset = sprite()
        val slots = OverlayPoseSlots()
        val topology = OverlaySpriteTopology.Frames()
        fun make(x: Long) = slots.capture(topology, x, 64, 64) { _, marks, labels ->
            marks.place(asset, x.toFloat(), 0f)
            labels.place(asset, 0f, x.toFloat())
        }
        val previous = checkNotNull(make(1))
        assertNotNull(OverlaySpriteTopology.translationOnly(previous.sprites))
        val delta = OverlayGeometryDelta<OverlaySpritePlacement>()
        delta.commit(previous.sprites, 64, 64, 0L)
        OverlaySpriteTopology.release(previous.sprites)
        val pending = checkNotNull(make(2))
        val acquired = OverlayRasterFrame.acquire(pending)
        OverlaySpriteTopology.release(pending.sprites)
        val incoming = checkNotNull(make(3))
        val incomingPose = incoming.sprites[0]
        assertNull(make(4))
        assertEquals(1f, previous.sprites[0].x, 0f)
        assertEquals(2f, acquired.frame.sprites[0].x, 0f)
        assertEquals(0..1, delta.changed(incoming.sprites, 64, 64, 0L))
        OverlaySpriteTopology.release(incoming.sprites)
        val next = checkNotNull(make(4))
        assertSame(incomingPose, next.sprites[0])
        slots.clearIdle()
        assertEquals(1f, previous.sprites[0].x, 0f)
        assertEquals(4f, next.sprites[0].x, 0f)
        delta.invalidate()
        acquired.close()
        OverlaySpriteTopology.release(next.sprites)
        val restored = checkNotNull(make(5))
        assertEquals(5f, restored.sprites[0].x, 0f)
        OverlaySpriteTopology.release(restored.sprites)
        OverlayRasterOwnership.trimIdle()
    }

    @Test fun ordinarySoloAndCombinedConsumeEachFrameOnceAndRetire() {
        val task=FutureTask {
            OverlayGlSprites(null,64,64).use {
                val baseline=checkNotNull(app.grandvisor.tiled.NativeHotPath.hudGlMemorySnapshot())
                for (role in listOf("map","tower","combined")) {
                    val asset=sprite()
                    val slots=OverlayPoseSlots(true)
                    val topology=OverlaySpriteTopology.Frames()
                    val renderer=NativeRetainedHudGl(64,64,role)
                    val audit=PlanA2ActivationEvidence.begin()
                    try {
                        repeat(4) { step ->
                            if(step==3)renderer.trimHidden()
                            val frame=checkNotNull(slots.capture(topology,step.toLong(),64,64){_,marks,labels->
                                marks.place(asset,step.toFloat(),0f)
                                labels.place(asset,20f,20f)
                                if(role=="combined")labels.place(asset,40f,40f)
                            })
                            try {
                                OverlayRasterFrame.acquire(frame).use { retained ->
                                    assertEquals(1,renderer.draw(frame,retained))
                                    assertEquals(if(step==0 || step==3)1 else 0,renderer.lastUploads)
                                }
                            } finally { OverlaySpriteTopology.release(frame.sprites) }
                        }
                        fun count(m:PlanA2ActivationEvidence.Metric)=audit.metrics.get(m.ordinal)
                        assertEquals(4L,count(PlanA2ActivationEvidence.Metric.HUD_DRAW_JNI_CALLS))
                        assertEquals(2L,count(PlanA2ActivationEvidence.Metric.HUD_DESCRIPTOR_PACKS))
                        assertEquals(2L,count(PlanA2ActivationEvidence.Metric.HUD_LEASED_POSITION_FRAMES))
                        assertEquals(2L,count(PlanA2ActivationEvidence.Metric.HUD_PRESENCE_JNI_CALLS))
                        assertEquals(0L,count(PlanA2ActivationEvidence.Metric.HUD_TEXTURE_CONVERSIONS))
                    } finally {
                        PlanA2ActivationEvidence.end(audit)
                        renderer.close()
                        renderer.close()
                        slots.clearIdle()
                        OverlayRasterOwnership.trimIdle()
                    }
                    assertArrayEquals(baseline,app.grandvisor.tiled.NativeHotPath.hudGlMemorySnapshot())
                }
            }
        }
        val thread=Thread(task,"OrdinaryRetainedOverlay").apply{start()}
        try{task.get(45,TimeUnit.SECONDS)}finally{thread.join(1000)}
    }

    @Test fun rustRetainedPosePacketMatchesCompleteDrawAndRejectsInvalidOrRetiredState(){
        val task=FutureTask {
            OverlayGlSprites(null,64,64).use {
                val owner=app.grandvisor.tiled.NativeHotPath.createHudGl(64,64)
                assertTrue(owner>0L)
                val packet=ByteBuffer.allocateDirect(1024*52).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val poses=ByteBuffer.allocateDirect(1024*8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                fun image():ByteArray{
                    val p=ByteBuffer.allocateDirect(64*64*4)
                    GL.glReadPixels(0,0,64,64,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,p)
                    return ByteArray(64*64*4).also{p.position(0);p.get(it)}
                }
                try{
                    assertEquals(-1,app.grandvisor.tiled.NativeHotPath.hudGlDrawPoses(owner,64,64,poses,1))
                    assertTrue(app.grandvisor.tiled.NativeHotPath.hudGlUploadTexture(owner,101L,4,4,IntArray(16){0xffff0000.toInt()}))
                    val memory=checkNotNull(app.grandvisor.tiled.NativeHotPath.hudGlMemorySnapshot())
                    assertTrue(memory[0]>=1&&memory[2]>=64&&memory[4]>=196608)
                    packet.putLong(0,101L);packet.putInt(8,4);packet.putInt(12,4)
                    packet.putFloat(16,4f);packet.putFloat(20,4f)
                    packet.putFloat(24,1f);packet.putFloat(28,1f);packet.putFloat(32,0f)
                    packet.putFloat(36,0f);packet.putFloat(40,0f);packet.putFloat(44,64f);packet.putFloat(48,64f)
                    assertEquals(1,app.grandvisor.tiled.NativeHotPath.hudGlDraw(owner,64,64,packet,1))
                    val before=image()
                    poses.putFloat(0,20f);poses.putFloat(4,24f)
                    assertEquals(1,app.grandvisor.tiled.NativeHotPath.hudGlDrawPoses(owner,64,64,poses,1))
                    val compact=image()
                    assertFalse(before.contentEquals(compact))
                    val red=((64-1-25)*64+21)*4
                    assertEquals(255,compact[red].toInt() and 255)
                    assertEquals(255,compact[red+3].toInt() and 255)
                    packet.putFloat(16,20f);packet.putFloat(20,24f)
                    assertEquals(1,app.grandvisor.tiled.NativeHotPath.hudGlDraw(owner,64,64,packet,1))
                    assertArrayEquals(compact,image())
                    poses.putFloat(0,Float.NaN)
                    assertEquals(-1,app.grandvisor.tiled.NativeHotPath.hudGlDrawPoses(owner,64,64,poses,1))
                    assertArrayEquals(compact,image())
                    val straight=IntArray(16){i->(i*17 shl 24) or ((255-i*9) shl 16) or (i*15 shl 8) or 127}
                    val converted=IntArray(straight.size){NativeRetainedHudGl.premultiplyArgb(straight[it])}
                    assertTrue(app.grandvisor.tiled.NativeHotPath.hudGlUploadTexture(owner,102L,4,4,converted))
                    assertTrue(app.grandvisor.tiled.NativeHotPath.hudGlUploadUnpremultipliedTexture(owner,103L,4,4,straight))
                    packet.putLong(0,102L);assertEquals(1,app.grandvisor.tiled.NativeHotPath.hudGlDraw(owner,64,64,packet,1))
                    val oldUpload=image()
                    packet.putLong(0,103L);assertEquals(1,app.grandvisor.tiled.NativeHotPath.hudGlDraw(owner,64,64,packet,1))
                    assertArrayEquals(oldUpload,image())
                    assertTrue(app.grandvisor.tiled.NativeHotPath.hudGlTrim(owner))
                    poses.putFloat(0,20f)
                    assertEquals(-1,app.grandvisor.tiled.NativeHotPath.hudGlDrawPoses(owner,64,64,poses,1))
                }finally{assertTrue(app.grandvisor.tiled.NativeHotPath.destroyHudGl(owner))}
            }
        }
        val thread=Thread(task,"RustHudPoseFixture").apply{start()}
        try{task.get(45,TimeUnit.SECONDS)}finally{thread.join(1000)}
    }

    @Test fun orderedTopologySurvivesTranslationButChangesOnReorderAndRetirement() {
        val a = sprite()
        val b = sprite()
        val frames = OverlaySpriteTopology.Frames()
        fun frame(x: Float, first: OverlaySpriteAsset, second: OverlaySpriteAsset) =
            frames.snapshot(arrayListOf(OverlaySpritePlacement(first, x, 0f), OverlaySpritePlacement(second, 0f, x)))
        val original = frame(0f, a, b)
        assertNull(OverlaySpriteTopology.translationOnly(original))
        val moved = frame(9f, a, b)
        assertSame(OverlaySpriteTopology.of(original), OverlaySpriteTopology.of(moved))
        assertEquals(0f, original[0].x, 0f)
        val reordered = frame(9f, b, a)
        assertNotSame(OverlaySpriteTopology.of(moved), OverlaySpriteTopology.of(reordered))
        assertNotSame(OverlaySpriteTopology.of(reordered), OverlaySpriteTopology.of(frames.snapshot(arrayListOf())))
        assertNull(OverlaySpriteTopology.of(listOf(OverlaySpritePlacement(a, 0f, 0f))))
    }

    @Test fun imperativeMotionOnlyBecomesObservableWhenCanvasRequestsIt() {
        val clock = HudMediaClock(10, androidx.compose.runtime.mutableLongStateOf(10),
            androidx.compose.runtime.mutableLongStateOf(0))
        clock.tick = { frame -> clock.publish(frame); 0L }
        assertEquals(30L, clock.beforeProducer(30))
        assertFalse(clock.hasDrawReader)
        clock.addDrawReader()
        assertEquals(30L, clock.motion.value)
        assertTrue(clock.hasDrawReader)
        clock.addDrawReader()
        clock.removeDrawReader()
        assertEquals(50L, clock.beforeProducer(50))
        assertEquals(50L, clock.motion.value)
        clock.removeDrawReader()
        assertFalse(clock.hasDrawReader)
        clock.beforeProducer(60)
        assertEquals(50L, clock.motion.value)
        clock.addDrawReader()
        assertEquals(60L, clock.motion.value)
        clock.removeDrawReader()
    }

    @Test fun parkedMapWakesOnceOnDemandAndRetiredProducerDoesNotResume() {
        val clock = HudMediaClock(10, androidx.compose.runtime.mutableLongStateOf(10),
            androidx.compose.runtime.mutableLongStateOf(0))
        var wakes = 0
        val resume: () -> Unit = { wakes++ }
        clock.setPlaybackPaused(true)
        clock.park(resume)
        clock.park(resume)
        clock.signalDemand()
        clock.signalDemand()
        assertEquals(1, wakes)
        clock.park(resume)
        clock.unpark(resume)
        clock.setPlaybackPaused(false)
        assertEquals(1, wakes)
        clock.setPlaybackPaused(true)
        clock.park(resume)
        clock.setPlaybackPaused(false)
        assertEquals(2, wakes)
    }

    @Test fun heldPitProjectionVisitsEachArcVertexOnceIncludingAcrossStartLine() {
        val visited = ArrayList<Float>()
        val arc = HeldPitArc.project(.95f, .05f) { at ->
            visited += at
            androidx.compose.ui.geometry.Offset(at, 1f)
        }
        assertEquals(49, visited.size)
        assertEquals(.95f, arc.ghost.x, .00001f)
        assertEquals(1.05f, visited.last(), .00001f)
    }

    @Test fun retainedRasterSetSurvivesMotionAndReleasesOnRetirement(){
        val a=sprite()
        val b=sprite()
        val initial=OverlaySpriteFrame(64,64,listOf(OverlaySpritePlacement(a,0f,0f)))
        val cache=OverlayRasterFrame.Cache()
        val first=checkNotNull(cache.acquire(initial))
        val bitmap=first.bitmap(a)
        try{
            repeat(120){i->
                checkNotNull(cache.acquire(initial.copy(sprites=listOf(OverlaySpritePlacement(a,i.toFloat(),0f))))).use{
                    assertSame(bitmap,it.bitmap(a))
                }
            }
            assertEquals(1L,cache.rebuilds)
            checkNotNull(cache.acquire(initial.copy(sprites=listOf(OverlaySpritePlacement(b,0f,0f))))).close()
            assertEquals(2L,cache.rebuilds)
            cache.trim();OverlayRasterOwnership.trimIdle()
            assertFalse(bitmap.isRecycled)
            first.close();OverlayRasterOwnership.trimIdle()
            assertTrue(bitmap.isRecycled)
        }finally{first.close();cache.close();OverlayRasterOwnership.trimIdle()}
        assertNull(cache.acquire(initial))
    }

    @Test fun nativeRecordingSurvivesTransformOnlyFrames() {
        val retained = OverlayNativeSpriteCache()
        val assets = List(22) { sprite() }
        try {
            repeat(600) { frame ->
                assets.forEachIndexed { i, asset ->
                    val node = retained.node(asset)
                    node.translationX = (frame + i).toFloat()
                    node.translationY = i.toFloat()
                    assertTrue(node.hasDisplayList())
                }
            }
            assertEquals(22L, retained.recordings)
            retained.node(assets.first()).discardDisplayList()
            assertTrue(retained.node(assets.first()).hasDisplayList())
            assertEquals(23L, retained.recordings)
        } finally { retained.clear() }
    }
    @Test fun transformedConnectorHasMatchingOpaqueInteriorAndTransparentExterior() {
        val asset = OverlaySpriteAsset(8, 4, Density(1f), LayoutDirection.Ltr) { drawRect(Color.Red) }
        asset.rasterLease().close()
        val placement = OverlaySpritePlacement(asset, 30f, 10f, scaleX = 2f, rotationDegrees = 90f)
        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(bitmap)
            placement.transform(canvas)
            asset.paint(canvas)
            assertEquals(android.graphics.Color.RED, bitmap.getPixel(28, 20))
            assertEquals(0, android.graphics.Color.alpha(bitmap.getPixel(31, 20)))
            val task = FutureTask {
                OverlayGlSprites(null, 64, 64).use { gl ->
                    gl.draw(OverlaySpriteFrame(64, 64, listOf(placement)), swap = false)
                    val pixel = ByteBuffer.allocateDirect(4)
                    for ((x, y) in listOf(28 to 20, 31 to 20, 28 to 27)) {
                        pixel.clear()
                        GL.glReadPixels(x, 63 - y, 1, 1, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixel)
                        assertEquals(android.graphics.Color.alpha(bitmap.getPixel(x, y)), pixel.get(3).toInt() and 255)
                        if (x == 28 && y == 20) assertTrue((pixel.get(0).toInt() and 255) > 200)
                    }
                }
            }
            val thread = Thread(task, "OverlayConnectorPixels").apply { start() }
            try { task.get(45, TimeUnit.SECONDS) } finally { thread.join(1000) }
        } finally { bitmap.recycle() }
    }

    @Test fun dedicatedGlesThreadDrawsPixelsAndReusesTextures() {
        val assets = List(22) { sprite().also { it.rasterLease().close() } }
        // Two pending/in-flight frames must pin the same immutable bitmap
        // independently, including duplicate placements in the first frame.
        val asset=assets.first()
        val placement=OverlaySpritePlacement(asset,0f,0f)
        val firstLease=OverlayRasterFrame.acquire(OverlaySpriteFrame(128,128,listOf(placement,placement)))
        val nextLease=OverlayRasterFrame.acquire(OverlaySpriteFrame(128,128,listOf(placement.copy(x=10f))))
        val raster=firstLease.bitmap(asset)
        try{
            assertSame(raster,nextLease.bitmap(asset))
            firstLease.close();firstLease.close()
            OverlayRasterOwnership.trimIdle()
            assertFalse(raster.isRecycled)
            assertSame(raster,nextLease.bitmap(asset))
            assertTrue(runCatching{firstLease.bitmap(asset)}.isFailure)
        }finally{firstLease.close();nextLease.close()}
        OverlayRasterOwnership.trimIdle()
        assertTrue(raster.isRecycled)
        val task = FutureTask {
            OverlayGlSprites(null, 128, 128).use { gl ->
                val first = OverlaySpriteFrame(128, 128, assets.mapIndexed { i, a ->
                    OverlaySpritePlacement(a, (i % 6 * 18).toFloat(), (i / 6 * 18).toFloat())
                })
                gl.draw(first, swap = false)
                val pixel = ByteBuffer.allocateDirect(4)
                GL.glReadPixels(1, 126, 1, 1, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixel)
                assertTrue((pixel.get(0).toInt() and 255) > 200)
                assertTrue((pixel.get(3).toInt() and 255) > 200)
                // Exact same geometry is not uploaded again. One moved
                // sprite rewrites exactly six 32-byte vertices when VBOs
                // are admitted; the fallback keeps the original pixel checks.
                val uploaded=gl.geometryUploadBytes
                gl.draw(first,swap=false)
                assertEquals(uploaded,gl.geometryUploadBytes)
                gl.draw(first.copy(sprites=first.sprites.mapIndexed{i,p->if(i==4)p.copy(x=p.x+1f)else p}),swap=false)
                if(gl.geometryVboActive)assertEquals(192L,gl.geometryUploadBytes-uploaded)
                repeat(120) { n ->
                    gl.draw(first.copy(sprites = first.sprites.map { it.copy(x = it.x + n % 8) }), swap = false)
                }
                assertEquals(22L, gl.uploads)
                gl.trimHidden()
                assertEquals(0L,gl.logicalTextureBytes)
                gl.draw(first,swap=false)
                assertEquals(44L,gl.uploads)
                GL.glReadPixels(127, 0, 1, 1, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixel)
                assertEquals(0, pixel.get(3).toInt() and 255)
                // Adjacent identical assets batch; intervening assets never reorder.
                val red = assets[0]
                val blue = OverlaySpriteAsset(16, 16, Density(1f), LayoutDirection.Ltr) {
                    drawRect(Color.Blue)
                }
                val ordered = listOf(OverlaySpritePlacement(red, 0f, 0f),
                    OverlaySpritePlacement(red, 16f, 0f),
                    OverlaySpritePlacement(blue, 0f, 0f),
                    OverlaySpritePlacement(red, 0f, 0f))
                gl.draw(OverlaySpriteFrame(128, 128, ordered), swap = false)
                assertEquals(3, gl.lastDrawCalls)
                pixel.clear()
                GL.glReadPixels(1, 126, 1, 1, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixel)
                assertTrue((pixel.get(0).toInt() and 255) > 200)
                assertTrue((pixel.get(2).toInt() and 255) < 20)
                gl.draw(OverlaySpriteFrame(128, 128, emptyList()), swap = false)
                assertEquals(0, gl.lastDrawCalls)
                pixel.clear()
                GL.glReadPixels(1, 126, 1, 1, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixel)
                assertEquals(0, pixel.get(3).toInt() and 255)
            }
        }
        val thread = Thread(task, "OverlayGlesInstrumentation").apply { start() }
        try { task.get(45, TimeUnit.SECONDS) } finally { thread.join(1000) }
    }

    @Test fun translationExperimentUploadsOnlyMovedPositionsAndMatchesLegacyOnRouteChanges() {
        val assets = listOf(sprite(), sprite())
        val first = OverlaySpriteFrame(64, 64, assets.mapIndexed { i, asset ->
            OverlaySpritePlacement(asset, 7.5f + i * 9f, 12.25f + i * 5f)
        })
        val second = first.copy(sprites = listOf(first.sprites[0], first.sprites[1].copy(x = 20.5f)))
        val clipped = second.copy(sprites = listOf(second.sprites[0].copy(rotationDegrees = 11f,
            clip = OverlaySpriteClip(8f, 3f, 48f, 52f)), second.sprites[1]))
        val task = FutureTask {
            fun render(split: Boolean): List<ByteArray> =
                OverlayGlSprites(null, 64, 64, translationGeometry = split).use { gl ->
                    var priorBytes = 0L
                    listOf(first, second, clipped, second).mapIndexed { i, frame ->
                        gl.draw(frame, swap = false)
                        if (i == 1 && gl.geometryVboActive)
                            assertEquals(if (split) 48L else 192L, gl.geometryUploadBytes - priorBytes)
                        priorBytes = gl.geometryUploadBytes
                        val pixels = ByteBuffer.allocateDirect(64 * 64 * 4)
                        GL.glReadPixels(0, 0, 64, 64, GL.GL_RGBA, GL.GL_UNSIGNED_BYTE, pixels)
                        ByteArray(pixels.capacity()).also { pixels.get(it) }
                    }
                }
            val expected = render(false)
            render(true).forEachIndexed { i, pixels -> assertArrayEquals(expected[i], pixels) }
        }
        val thread = Thread(task, "PitwallSplitPoseTest").apply { start() }
        try { task.get(30, TimeUnit.SECONDS) } finally { thread.join(1000) }
    }

    @Test fun atlasPreservesOrderedTranslucentPixelsAndReusesPage() {
        val assets = List(22) { i ->
            OverlaySpriteAsset(16, 16, Density(1f), LayoutDirection.Ltr) {
                drawRect(if (i % 2 == 0) Color.Red.copy(alpha=.6f) else Color.Blue.copy(alpha=.7f))
                drawCircle(Color.White, 3f, Offset(7f,8f))
            }.also { it.rasterLease().close() }
        }
        val frame = OverlaySpriteFrame(128,128,assets.mapIndexed { i,a ->
            OverlaySpritePlacement(a,(i%6*12).toFloat()+.25f,(i/6*12).toFloat()+.5f,
                rotationDegrees=if(i%3==0) 9f else 0f,
                clip=if(i%2==0)OverlaySpriteClip(5f,4f,53f,43f)else null)
        })
        val task = FutureTask {
            fun pixels(): ByteArray {
                val buf = ByteBuffer.allocateDirect(128*128*4)
                GL.glReadPixels(0,0,128,128,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,buf)
                return ByteArray(128*128*4).also { buf.get(it) }
            }
            val baseline = OverlayGlSprites(null,128,128).use { gl ->
                gl.draw(frame,swap=false); assertEquals(22,gl.lastDrawCalls); pixels()
            }
            OverlayGlSprites(null,128,128,atlasRequested=true).use { gl ->
                gl.draw(frame,swap=false)
                assertTrue(gl.lastUsedAtlas); assertEquals(1,gl.lastDrawCalls)
                val actual = pixels()
                for(i in actual.indices) assertTrue("atlas pixel channel $i",
                    kotlin.math.abs((actual[i].toInt() and 255)-(baseline[i].toInt() and 255)) <= 3)
                val uploaded = gl.uploads
                repeat(20) { n -> gl.draw(frame.copy(sprites=frame.sprites.map { it.copy(x=it.x+n) }),swap=false) }
                assertEquals(uploaded,gl.uploads); assertEquals(1,gl.lastDrawCalls)
                val replacement=OverlaySpriteAsset(16,16,Density(1f),LayoutDirection.Ltr){drawRect(Color.Green)}
                val changed=frame.copy(sprites=frame.sprites.mapIndexed { index,sprite ->
                    if(index==0)sprite.copy(asset=replacement)else sprite
                })
                gl.draw(changed,swap=false)
                assertEquals(uploaded+1,gl.uploads)
                assertEquals(1L,gl.incrementalUploads)
                assertTrue(gl.lastUsedAtlas)
                // Every one of 22 labels can change every telemetry update.
                // Equal-size slot replacement must not grow the atlas or keep
                // old asset/painter objects as GPU cache keys.
                val pageBytes=gl.logicalTextureBytes
                repeat(24) { generation ->
                    val churn=frame.copy(sprites=frame.sprites.mapIndexed { index,sprite ->
                        val next=OverlaySpriteAsset(16,16,Density(1f),LayoutDirection.Ltr) {
                            drawRect(if((generation+index)%2==0)Color.Green else Color.Blue)
                        }
                        sprite.copy(asset=next)
                    })
                    gl.draw(churn,swap=false)
                    assertTrue(gl.lastUsedAtlas)
                    assertEquals(pageBytes,gl.logicalTextureBytes)
                    assertEquals(22,gl.logicalTextureEntries)
                }
                assertEquals(1L+24*22,gl.incrementalUploads)
                // Padded page cannot hold a max-width legacy asset; preserve fallback.
                val wide = OverlaySpriteAsset(1024,4,Density(1f),LayoutDirection.Ltr) { drawRect(Color.Green) }
                gl.draw(OverlaySpriteFrame(128,128,listOf(OverlaySpritePlacement(wide,0f,0f))),swap=false)
                assertFalse(gl.lastUsedAtlas); assertEquals(1,gl.lastDrawCalls)
                val fallbackPixels = pixels()
                assertTrue((fallbackPixels[(126*128+1)*4+1].toInt() and 255) > 200)
            }
        }
        val thread = Thread(task,"OverlayAtlasParity").apply { start() }
        try { task.get(45,TimeUnit.SECONDS) } finally { thread.join(1000) }
    }

    @Test fun es3InstanceCandidateMatchesAtlasOrReportsFallback() {
        val assets=List(22) { i ->
            OverlaySpriteAsset(16,16,Density(1f),LayoutDirection.Ltr) {
                drawRect(if(i%2==0) Color.Red.copy(alpha=.6f) else Color.Blue.copy(alpha=.7f))
                drawCircle(Color.White,3f,Offset(7f,8f))
            }.also { it.rasterLease().close() }
        }
        val frame=OverlaySpriteFrame(128,128,assets.mapIndexed { i,a ->
            OverlaySpritePlacement(a,(i%6*12).toFloat()+.25f,(i/6*12).toFloat()+.5f,
                rotationDegrees=if(i%3==0) 9f else 0f,
                clip=if(i%2==0)OverlaySpriteClip(5f,4f,53f,43f)else null)
        })
        val task=FutureTask {
            fun pixels():ByteArray {
                val buffer=ByteBuffer.allocateDirect(128*128*4)
                GL.glReadPixels(0,0,128,128,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,buffer)
                return ByteArray(128*128*4).also { buffer.get(it) }
            }
            val reference=OverlayGlSprites(null,128,128,atlasRequested=true).use { gl ->
                gl.draw(frame,swap=false); assertTrue(gl.lastUsedAtlas); pixels()
            }
            OverlayGlSprites(null,128,128,atlasRequested=true,instancingRequested=true).use { gl ->
                val capable=gl.instancingAvailable
                gl.draw(frame,swap=false); assertTrue(gl.lastUsedAtlas)
                if(capable) assertTrue("ES3 available but instance draw fell back",gl.lastUsedInstancing)
                assertEquals(1,gl.lastDrawCalls)
                val actual=pixels()
                for(i in actual.indices) assertTrue("ES3 atlas pixel $i",
                    kotlin.math.abs((actual[i].toInt() and 255)-(reference[i].toInt() and 255))<=3)
                android.util.Log.i("PitwallOverlayPerf","HUD_ES3_PBUFFER_ACTIVE="+gl.lastUsedInstancing)
                val wide=OverlaySpriteAsset(1024,4,Density(1f),LayoutDirection.Ltr) { drawRect(Color.Green) }
                gl.draw(OverlaySpriteFrame(128,128,listOf(OverlaySpritePlacement(wide,0f,0f))),swap=false)
                assertFalse(gl.lastUsedInstancing); assertFalse(gl.lastUsedAtlas)
                assertTrue((pixels()[(126*128+1)*4+1].toInt() and 255)>200)
            }
        }
        val thread=Thread(task,"OverlayInstancingParity").apply { start() }
        try { task.get(45,TimeUnit.SECONDS) } finally { thread.join(1000) }
    }

    @Test fun windowDamageCandidateMatchesFullRedrawAcrossBufferReuse() {
        // ImageReader is an independently owned CLEAR RGBA buffer queue, not the
        // player surface. Compare every delivered pixel, including removed trails.
        val red = OverlaySpriteAsset(12, 12, Density(1f), LayoutDirection.Ltr) {
            drawRect(Color.Red.copy(alpha=.7f))
        }.also { it.rasterLease().close() }
        val blue = OverlaySpriteAsset(16, 16, Density(1f), LayoutDirection.Ltr) {
            drawRect(Color.Blue.copy(alpha=.6f))
        }.also { it.rasterLease().close() }
        val size = 64
        val frames = (0 until 12).map { n ->
            OverlaySpriteFrame(size,size, listOf(
                OverlaySpritePlacement(blue,20f,20f),
                OverlaySpritePlacement(red,(8+(n%6)*4).toFloat(),(10+(n%4)*4).toFloat(),
                    rotationDegrees=n*7f,clip=OverlaySpriteClip(2f,5f,(28+n).toFloat(),38f))))
        } + OverlaySpriteFrame(size,size,emptyList())
        val task = FutureTask {
            fun render(damage:Boolean): Pair<List<ByteArray>,Int> {
                val reader = android.media.ImageReader.newInstance(size,size,
                    android.graphics.PixelFormat.RGBA_8888,3,
                    android.hardware.HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or android.hardware.HardwareBuffer.USAGE_CPU_READ_OFTEN)
                try {
                    val out = ArrayList<ByteArray>()
                    var active = 0
                    OverlayGlSprites(reader.surface,size,size,atlasRequested=true,
                        damageRequested=damage).use { gl ->
                        for ((index,frame) in frames.withIndex()) {
                            gl.draw(frame,swap=false)
                            android.opengl.GLES20.glFinish()
                            val stamp=android.os.SystemClock.elapsedRealtimeNanos()
                            assertTrue(android.opengl.EGLExt.eglPresentationTimeANDROID(android.opengl.EGL14.eglGetCurrentDisplay(),android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW),stamp))
                            gl.swap()
                            if (gl.lastUsedDamage) active++
                            val deadline = android.os.SystemClock.elapsedRealtime()+3000L
                            var image = reader.acquireNextImage()
                            while(android.os.SystemClock.elapsedRealtime()<deadline && (image==null || image.timestamp!=stamp)) {
                                image?.let{check(it.timestamp<stamp){"Unexpected future buffer ${it.timestamp} > $stamp"};it.close()}
                                android.os.SystemClock.sleep(2)
                                image=reader.acquireNextImage()
                            }
                            assertEquals("Missing exact queued frame timestamp",stamp,requireNotNull(image).timestamp)
                            requireNotNull(image) { "No clear window buffer delivered" }.use { acquired ->
                                val plane=acquired.planes.single()
                                check(plane.pixelStride==4)
                                val pixels=ByteArray(size*size*4)
                                val bytes=plane.buffer
                                for(y in 0 until size) for(x in 0 until size) for(c in 0..3)
                                    pixels[(y*size+x)*4+c]=bytes.get(y*plane.rowStride+x*plane.pixelStride+c)
                                out.add(pixels)
                            }
                        }
                    }
                    return out to active
                } finally { reader.close() }
            }
            val (reference,baselineDamage)=render(false)
            val (candidate,active)=render(true)
            assertEquals(0,baselineDamage)
            assertEquals(reference.size,candidate.size)
            assertTrue("No visible marker in reference",reference.first().any { it.toInt()!=0 })
            for(i in reference.indices) assertArrayEquals("window frame $i",reference[i],candidate[i])
            assertTrue("Stale trails in final frame",candidate.last().all { it.toInt()==0 })
            android.util.Log.i("PitwallOverlayPerf","HUD_WINDOW_DAMAGE_ACTIVE=$active")
        }
        val thread=Thread(task,"OverlayDamageWindowParity").apply { start() }
        try { task.get(90,TimeUnit.SECONDS) } finally { thread.join(1000) }
    }

    @Test fun fineTowerRegionsKeepUnchangedAssetsAndPixels() {
        val density=Density(1f)
        val driver=DriverInfo("1","MAX",android.graphics.Color.BLUE)
        val sectors=List(3){SectorCell("28.123",Pace.GREEN,listOf(1,2,3,0,1,2))}
        val state=CardState(1,sectors,sectors,0L,SectorCell("1:24.123",Pace.GREEN),"+0.321",
            false,toLeader="+0.321",ahead="+0.123",bestLap=SectorCell("1:23.123",Pace.PURPLE))
        val legacy=TowerSpriteCache(density,LayoutDirection.Ltr,false)
        val fine=TowerSpriteCache(density,LayoutDirection.Ltr,true)
        fun frame(cache:TowerSpriteCache,speed:Int):List<OverlaySpritePlacement> {
            val out=ArrayList<OverlaySpritePlacement>()
            cache.beginFrame()
            cache.append(out,361,32,0,driver,"1",state,Tyre("SOFT",4),speed,6,"km/h",true,null)
            cache.endFrame()
            return out
        }
        fun pixels(sprites:List<OverlaySpritePlacement>):IntArray {
            val bitmap=android.graphics.Bitmap.createBitmap(361,32,android.graphics.Bitmap.Config.ARGB_8888)
            try {
                val canvas=android.graphics.Canvas(bitmap)
                sprites.forEach{sprite->
                    val saved=canvas.save()
                    try{sprite.clip?.let{canvas.clipRect(it.left,it.top,it.right,it.bottom)}
                        sprite.asset.rasterLease().use{lease->canvas.drawBitmap(lease.bitmap,sprite.x,sprite.y,null)}
                    }finally{canvas.restoreToCount(saved)}
                }
                return IntArray(361*32).also{bitmap.getPixels(it,0,361,0,0,361,32)}
            }finally{bitmap.recycle()}
        }
        val first=frame(fine,250)
        val second=frame(fine,251)
        assertEquals(6,first.size)
        assertEquals(5,first.zip(second).count{(a,b)->a.asset===b.asset})
        val expected=pixels(frame(legacy,251));val actual=pixels(second)
        for(i in expected.indices) for(shift in intArrayOf(0,8,16,24))
            assertTrue("tower pixel $i channel $shift",
                kotlin.math.abs((expected[i] ushr shift and 255)-(actual[i] ushr shift and 255))<=3)
        // Exercise the same split at fractional scale and with/without backdrop;
        // no tolerance increase or blank-reference shortcut.
        for(width in listOf(220,287,361)) for(highlight in listOf(false,true)) {
            fun sample(cache:TowerSpriteCache,speed:Int):IntArray {
                val sprites=ArrayList<OverlaySpritePlacement>()
                cache.beginFrame()
                cache.append(sprites,width,32,0,driver,"1",state,Tyre("SOFT",4),speed,6,"km/h",highlight,null)
                cache.endFrame()
                return pixels(sprites)
            }
            val control=TowerSpriteCache(density,LayoutDirection.Ltr,false)
            val tiled=TowerSpriteCache(density,LayoutDirection.Ltr,true)
            for(speed in listOf(250,251,312)) {
                val full=sample(control,speed); val split=sample(tiled,speed)
                assertTrue("blank tower reference width=$width",full.any{it!=0})
                for(i in full.indices) for(shift in intArrayOf(0,8,16,24))
                    assertTrue("tower width=$width highlight=$highlight speed=$speed pixel=$i channel=$shift",
                        kotlin.math.abs((full[i] ushr shift and 255)-(split[i] ushr shift and 255))<=3)
            }
        }
    }

    @Test fun clippedTowerSpriteMatchesReferenceAndDoesNotBleedIntoHeader() {
        val asset=OverlaySpriteAsset(16,16,Density(1f),LayoutDirection.Ltr) {
            drawRect(Color.Red)
            drawRect(Color.Green,topLeft=Offset(0f,8f),size=androidx.compose.ui.geometry.Size(16f,8f))
        }.also{it.rasterLease().close()}
        val frame=OverlaySpriteFrame(32,32,listOf(OverlaySpritePlacement(asset,8f,0f,
            clip=OverlaySpriteClip(8f,8f,24f,12f))))
        // The same placement path is used by the retained native view and
        // its software fallback. Clip before transform, not in asset space.
        val native=android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            frame.sprites.single().draw(android.graphics.Canvas(native))
            assertEquals(0,native.getPixel(10,6))
            assertEquals(android.graphics.Color.GREEN,native.getPixel(10,9))
            assertEquals(0,native.getPixel(10,13))
            assertEquals(0,native.getPixel(25,9))
        } finally { native.recycle() }
        val task=FutureTask {
            for(atlas in listOf(false,true))OverlayGlSprites(null,32,32,atlasRequested=atlas).use{gl->
                gl.draw(frame,swap=false)
                val pixel=ByteBuffer.allocateDirect(4)
                fun read(x:Int,y:Int):List<Int>{
                    pixel.clear();GL.glReadPixels(x,31-y,1,1,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,pixel)
                    return (0..3).map{pixel.get(it).toInt() and 255}
                }
                assertEquals(listOf(0,0,0,0),read(10,6))
                assertEquals(listOf(0,255,0,255),read(10,9))
                assertEquals(listOf(0,0,0,0),read(10,13))
                assertEquals(listOf(0,0,0,0),read(25,9))
            }
        }
        val thread=Thread(task,"HudClippedRowPixels").apply{start()}
        try{task.get(45,TimeUnit.SECONDS)}finally{thread.join(1000)}
    }

    @Test fun groupedPitRasterModulatesCompletedOverlapsOnlyOnce(){
        val painter:androidx.compose.ui.graphics.drawscope.DrawScope.()->Unit={
            drawRect(Color.Red)
            drawRect(Color.Blue,topLeft=androidx.compose.ui.geometry.Offset(8f,0f))
        }
        for(alpha in listOf(0f,.25f,.65f,1f)){
            val grouped=OverlaySpriteAsset.grouped(16,16,Density(1f),LayoutDirection.Ltr,alpha,painter)
            grouped.rasterLease().use{lease->
                val red=lease.bitmap.getPixel(2,2)
                val blue=lease.bitmap.getPixel(12,2)
                val expected=(255*alpha+.5f).toInt()
                assertEquals(expected,android.graphics.Color.alpha(red))
                assertEquals(expected,android.graphics.Color.alpha(blue))
                if(expected>0){
                    assertEquals(255,android.graphics.Color.red(red))
                    assertEquals(255,android.graphics.Color.blue(blue))
                    assertEquals(0,android.graphics.Color.red(blue))
                }
            }
        }
    }

    @Test fun swappyClearWindowLifecycleAndRecreation() = HudSwappyRuntimeFixture.verify()

    @Test fun rawHostWakesAtSameClockAndRetiresAfterResizeAndDetach() {
        val instrumentation=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val activity=instrumentation.startActivitySync(android.content.Intent(
            instrumentation.targetContext,app.grandvisor.scene.SingleDecoderSceneTestActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as app.grandvisor.scene.SingleDecoderSceneTestActivity
        val failed=java.util.concurrent.atomic.AtomicBoolean(false)
        var view:OverlayRawMarkerView?=null
        val oldRecording=OverlayAtlasExperiment.recording
        val baseline=HudRawSurfaceAdmission.count()
        fun await(label:String,condition:()->Boolean) {
            val end=android.os.SystemClock.elapsedRealtime()+12_000L
            while(android.os.SystemClock.elapsedRealtime()<end) {
                var ready=false
                instrumentation.runOnMainSync{ready=condition()}
                assertFalse("Raw host failure during "+label,failed.get())
                if(ready)return
                android.os.SystemClock.sleep(40)
            }
            throw AssertionError("Raw host did not complete "+label)
        }
        fun source(color:Color):OverlaySpriteSource {
            val asset=OverlaySpriteAsset(16,16,Density(1f),LayoutDirection.Ltr){drawRect(color)}
            return OverlaySpriteSource({0L}){_,w,h->OverlaySpriteFrame(w,h,listOf(OverlaySpritePlacement(asset,0f,0f)))}
        }
        try {
            instrumentation.runOnMainSync {
                OverlayAtlasExperiment.recording=true
                view=OverlayRawMarkerView(activity,"lifecycle-proof"){failed.set(true)}
                activity.root.addView(checkNotNull(view),android.widget.FrameLayout.LayoutParams(64,64))
                checkNotNull(view).update(source(Color.Red))
            }
            await("initial swap"){checkNotNull(view).presented && checkNotNull(view).atlasProof().frames>0L}
            var before=0L
            instrumentation.runOnMainSync{before=checkNotNull(view).atlasProof().frames}
            android.os.SystemClock.sleep(500)
            instrumentation.runOnMainSync{
                assertEquals("Stationary raw host swapped again",before,checkNotNull(view).atlasProof().frames)
                checkNotNull(view).update(source(Color.Blue))
            }
            await("same-clock content wake"){checkNotNull(view).atlasProof().frames>before}
            // Keep the same media clock and source while hiding the host.
            // Returning must present even if the platform recreates its surface.
            var hiddenGeneration=0L
            var hiddenFrames=0L
            instrumentation.runOnMainSync {
                hiddenGeneration=checkNotNull(view).surfaceGeneration
                hiddenFrames=checkNotNull(view).atlasProof().frames
                checkNotNull(view).visibility=android.view.View.INVISIBLE
            }
            android.os.SystemClock.sleep(250)
            instrumentation.runOnMainSync {
                checkNotNull(view).visibility=android.view.View.VISIBLE
            }
            await("stationary visibility restore"){
                val host=checkNotNull(view)
                host.presented && (if(host.surfaceGeneration!=hiddenGeneration) host.atlasProof().frames>0L
                    else host.atlasProof().frames>hiddenFrames)
            }
            instrumentation.runOnMainSync{
                checkNotNull(view).layoutParams=android.widget.FrameLayout.LayoutParams(96,48)
            }
            await("replacement surface"){checkNotNull(view).width==96 && checkNotNull(view).height==48 &&
                checkNotNull(view).presented && HudRawSurfaceAdmission.count()==baseline+1}
            instrumentation.runOnMainSync{activity.root.removeView(checkNotNull(view))}
            await("owner retirement"){HudRawSurfaceAdmission.count()==baseline}
        } finally {
            instrumentation.runOnMainSync{
                view?.let{activity.root.removeView(it)}
                OverlayAtlasExperiment.recording=oldRecording
                activity.finish()
            }
        }
    }
    @Test fun glesTextureViewRequalifiesAtSameClockAfterResizeAndRecreation(){
        val inst=androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val activity=inst.startActivitySync(android.content.Intent(
            inst.targetContext,app.grandvisor.scene.SingleDecoderSceneTestActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as app.grandvisor.scene.SingleDecoderSceneTestActivity
        val failed=java.util.concurrent.atomic.AtomicBoolean(false)
        val baseline=HudWorkerAdmission.count()
        var host:OverlayGlMarkerView?=null
        var acquired=false
        var proofs=0
        var invalidations=0
        val asset=sprite()
        val source=OverlaySpriteSource({0L}){_,w,h->
            OverlaySpriteFrame(w,h,listOf(OverlaySpritePlacement(asset,0f,0f)))
        }
        fun await(label:String,predicate:()->Boolean){
            val until=android.os.SystemClock.elapsedRealtime()+12_000L
            while(android.os.SystemClock.elapsedRealtime()<until){
                var ready=false
                inst.runOnMainSync{ready=predicate()}
                assertFalse("GLES failed during "+label,failed.get())
                if(ready)return
                android.os.SystemClock.sleep(40)
            }
            throw AssertionError("GLES texture did not complete "+label)
        }
        fun create():OverlayGlMarkerView=OverlayGlMarkerView(activity,"map",
            atlasRequested=false,instancingRequested=false,damageRequested=false,
            swappyRequested=false,coordinated=false,recording=true,hintRequested=false,
            firstEffective={_,_,_,_,_,_,_->proofs++},
            onInvalidated={invalidations++},onTexturePresented={acquired=it},
            failed={failed.set(true)}).also{it.update(source)}
        try{
            inst.runOnMainSync{
                host=create()
                activity.root.addView(checkNotNull(host),android.widget.FrameLayout.LayoutParams(0,0))
            }
            inst.waitForIdleSync()
            inst.runOnMainSync{assertEquals(baseline,HudWorkerAdmission.count());assertFalse(acquired)}
            inst.runOnMainSync{checkNotNull(host).layoutParams=android.widget.FrameLayout.LayoutParams(64,64)}
            await("first valid size and acquired frame"){acquired&&proofs>0&&checkNotNull(host).atlasProof().frames>0}
            var before=0
            var beforeInvalidations=0
            inst.runOnMainSync{
                before=proofs;beforeInvalidations=invalidations
                checkNotNull(host).layoutParams=android.widget.FrameLayout.LayoutParams(96,48)
            }
            await("resized stationary clock proof"){acquired&&proofs>before&&invalidations>beforeInvalidations&&
                checkNotNull(host).width==96&&checkNotNull(host).height==48}
            inst.runOnMainSync{activity.root.removeView(checkNotNull(host))}
            await("EGL retirement"){HudWorkerAdmission.count()==baseline}
            inst.runOnMainSync{
                before=proofs
                activity.root.addView(checkNotNull(host),android.widget.FrameLayout.LayoutParams(64,64))
            }
            await("recreated texture proof"){acquired&&proofs>before&&checkNotNull(host).atlasProof().frames>0}
            inst.runOnMainSync{
                val v=checkNotNull(host)
                v.release();activity.root.removeView(v)
            }
            await("final retirement"){HudWorkerAdmission.count()==baseline}
        }finally{
            inst.runOnMainSync{
                host?.let{it.release();activity.root.removeView(it)}
                activity.finish()
            }
        }
    }
}

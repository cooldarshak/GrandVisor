package app.grandvisor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLSurface
import android.opengl.GLES20 as GL
import android.opengl.GLUtils
import app.grandvisor.scene.SceneEglDisplays
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** GLES2 compatibility baseline. Overlay only; pbuffer is test-only.
 * Lease registry prevents termination of a display still used by video. */
internal class HudEglInitializationRetirementFailure(cause:Throwable):IllegalStateException("HUD initialization retirement unverified",cause)

internal class OverlayGlSprites(surface: Any?, width: Int, height: Int,
    private val atlasRequested: Boolean = false,
    private val instancingRequested: Boolean = false,
    private val damageRequested: Boolean = false,
    swappyActivity:android.app.Activity?=null,
    presentationEligible:Boolean=false, private val recording:Boolean=OverlayAtlasExperiment.recording,
    private val translationGeometry: Boolean = OverlayAtlasExperiment.translationGeometry,
    private val nativeHudRequested:Boolean=false, private val nativeHudRole:String="map") : AutoCloseable {
    private val gpuAdmission = OverlayGpuAdmission.acquire()
    private val lease = try { SceneEglDisplays.acquire() }
        catch(error:Throwable){OverlayGpuAdmission.release(gpuAdmission);throw error}
    private val display = lease.display
    private val graphics = app.grandvisor.scene.SceneGraphicsOwners.process
    private val graphicsId = graphics.newId()
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var vertexShader = 0
    private var fragmentShader = 0
    private var aPosition = -1
    private var aUv = -1
    private var aClip = -1
    private var viewport = -1
    // One bounded direct geometry buffer per worker. Six vertices per sprite;
    // adjacent equal textures can be drawn together without reordering alpha.
    // Lazily allocate Kotlin staging only for the Kotlin GLES fallback. The
    // Rust candidate owns its own bounded retained CPU/GPU geometry.
    private val vertices by lazy(LazyThreadSafetyMode.NONE) {
        ByteBuffer.allocateDirect(OVERLAY_MAX_PLACEMENTS * 6 * 8 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
    // GPU caches must not retain an asset's raster or its painter closure.
    // damageId is an immutable process-unique asset identity, not a content
    // hash. The latest frame alone owns the actual upload source.
    private data class Texture(val name: Int, val bytes: Long)
    private val textures = LinkedHashMap<Long, Texture>(128, .75f, true)
    private val textureId = IntArray(1)
    private var bytes = 0L
    private var atlasTexture = 0
    private var atlasSide = 0
    private var atlasRevision=0L
    private var refusedAtlas: OverlaySpriteTopology? = null
    private var residentTopology: OverlaySpriteTopology? = null
    private var legacyTopology: OverlaySpriteTopology? = null
    private val runEnds = IntArray(OVERLAY_MAX_PLACEMENTS)
    private val runTextures = IntArray(OVERLAY_MAX_PLACEMENTS)
    private var runCount = 0
    private var splitStaticCount = 0
    var textureRunBuilds = 0L
        private set
    var lastSplitGeometry = false
        private set
    private val legacyDelta=OverlayGeometryDelta<OverlaySpritePlacement>()
    internal var geometryUploadBytes=0L
        private set
    private val atlasRegions = LinkedHashMap<Long, OverlayAtlasRegion>()
    internal val logicalTextureBytes get() = bytes + atlasSide.toLong() * atlasSide * 4L
    internal val logicalTextureEntries get() = textures.size + atlasRegions.size
    internal var peakLogicalTextureBytes = 0L
        private set
    internal var peakUploadScratchBytes = 0L
        private set
    var lastUsedAtlas = false
        private set
    private var instanced: OverlayInstancedSprites? = null
    private var fenceProbe:HudGpuFenceProbe?=null
    fun takeFenceProof()=fenceProbe?.take()?:OverlayAtlasProof()
    private var presentation:HudPresentationProbe?=null
    fun takePresentationProof()=presentation?.take()?:OverlayAtlasProof()
    fun pollPresentation(){presentation?.poll()}
    fun hasPendingPresentation()=presentation?.hasPending()==true
    fun finishPresentationProof():OverlayAtlasProof {
        val probe=presentation?:return OverlayAtlasProof()
        probe.close()
        return probe.take()
    }
    private var legacyVbo = 0
    var lastUsedInstancing = false
        private set
    val instancingAvailable: Boolean get() = instanced != null
    private val damageHistory=if(damageRequested && surface!=null) HudDamageHistory() else null
    private var damageAvailable=false
    private val bufferAge=IntArray(1)
    private var pendingDamage:HudDamageHistory.Plan?=null
    var lastUsedDamage=false
        private set
    private var swappy:HudSwappy?=null
    private var nativeHud:NativeRetainedHudGl?=null
    var lastUsedNativeHud=false
        private set
    val nativeHudActive get()=nativeHud!=null
    var lastUsedSwappy=false
        private set
    private var closed = false
    var uploads = 0L
        private set
    var incrementalUploads=0L
        private set
    var lastDrawCalls = 0
        private set
    init {
        try {
            require(width > 0 && height > 0)
            check(EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API))
            fun open(version:Int):Boolean {
                val configs=arrayOfNulls<EGLConfig>(1)
                val count=IntArray(1)
                val attrs=intArrayOf(EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,
                    EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,
                    EGL14.EGL_DEPTH_SIZE,0,EGL14.EGL_STENCIL_SIZE,0,
                    EGL14.EGL_RENDERABLE_TYPE,if(version==3) 0x40 else EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE,if(surface==null) EGL14.EGL_PBUFFER_BIT else EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_NONE)
                if(!EGL14.eglChooseConfig(display,attrs,0,configs,0,1,count,0) || count[0]==0) return false
                val config=checkNotNull(configs[0])
                context=EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,version,EGL14.EGL_NONE),0)
                if(context==EGL14.EGL_NO_CONTEXT) return false
                window=if(surface==null) EGL14.eglCreatePbufferSurface(display,config,
                    intArrayOf(EGL14.EGL_WIDTH,width,EGL14.EGL_HEIGHT,height,EGL14.EGL_NONE),0)
                else EGL14.eglCreateWindowSurface(display,config,surface,intArrayOf(EGL14.EGL_NONE),0)
                if(window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context)) return true
                if(window!=EGL14.EGL_NO_SURFACE) check(EGL14.eglDestroySurface(display,window))
                check(EGL14.eglDestroyContext(display,context))
                window=EGL14.EGL_NO_SURFACE; context=EGL14.EGL_NO_CONTEXT
                EGL14.eglGetError()
                return false
            }
            val es3=instancingRequested && atlasRequested && open(3)
            if(!es3) { EGL14.eglGetError(); check(open(2)) }
            if(es3) {
                if(recording)fenceProbe=HudGpuFenceProbe()
                instanced=OverlayInstancedSprites.create()
            }
            val nativeEligible=nativeHudRequested&&surface!=null&&!atlasRequested&&!instancingRequested&&!damageRequested&&swappyActivity==null
            if(nativeEligible)nativeHud=runCatching{NativeRetainedHudGl(width,height,nativeHudRole)}.getOrNull()
            if(nativeHudRequested&&nativeHud==null)android.util.Log.i("GrandVisorA3HUD",
                "HUD_GLES requested=RUST actual=ANDROID_GLES fallback=INITIALIZATION_OR_UNSUPPORTED_VECTOR")
            graphics.record(graphicsId,app.grandvisor.scene.SceneGraphicsOwners.Owner(
                "HUD_GLES",graphicsId,0L,1,if(surface==null) 0 else 1,0,0,0,width,height,
                pbuffers=if(surface==null) 1 else 0))
            if(nativeHud==null){
            // VBOs are core GLES2. A failed admission retains the existing
            // client-buffer path; never change the video EGL context.
            val ids=IntArray(1)
            GL.glGenBuffers(1,ids,0);legacyVbo=ids[0]
            if(legacyVbo!=0){
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER,legacyVbo)
                GL.glBufferData(GL.GL_ARRAY_BUFFER,vertices.capacity()*4,null,GL.GL_STREAM_DRAW)
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER,0)
            }
            if(legacyVbo==0||GL.glGetError()!=GL.GL_NO_ERROR){
                if(legacyVbo!=0)GL.glDeleteBuffers(1,ids,0)
                legacyVbo=0
                repeat(8){GL.glGetError()}
            }
            if(damageHistory!=null) {
                val extensions=EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS)?.split(' ')?.toSet().orEmpty()
                damageAvailable="EGL_EXT_buffer_age" in extensions && "EGL_KHR_partial_update" in extensions &&
                    "EGL_KHR_swap_buffers_with_damage" in extensions && app.grandvisor.tiled.NativeHotPath.available()
            }
            val precision=IntArray(1)
            GL.glGetShaderPrecisionFormat(GL.GL_FRAGMENT_SHADER,GL.GL_HIGH_FLOAT,IntArray(2),0,precision,0)
            val clipPrecision=if(precision[0]>0)"highp" else "mediump"
            vertexShader = shader(GL.GL_VERTEX_SHADER, """
                attribute vec2 aPosition;
                attribute vec2 aUv;
                attribute vec4 aClip;
                uniform vec2 uViewport;
                varying mediump vec2 vUv;
                varying $clipPrecision vec2 vPoint;
                varying $clipPrecision vec4 vClip;
                void main() {
                    gl_Position = vec4(aPosition.x / uViewport.x * 2.0 - 1.0,
                        1.0 - aPosition.y / uViewport.y * 2.0, 0.0, 1.0);
                    vUv = aUv;
                    vPoint = aPosition/uViewport;
                    vClip = aClip;
                }
            """.trimIndent())
            fragmentShader = shader(GL.GL_FRAGMENT_SHADER, """
                precision mediump float;
                uniform sampler2D uTexture;
                varying mediump vec2 vUv;
                varying $clipPrecision vec2 vPoint;
                varying $clipPrecision vec4 vClip;
                void main() {
                    if(vPoint.x<vClip.x || vPoint.y<vClip.y || vPoint.x>=vClip.z || vPoint.y>=vClip.w) discard;
                    gl_FragColor = texture2D(uTexture, vUv);
                }
            """.trimIndent())
            program = GL.glCreateProgram()
            GL.glAttachShader(program, vertexShader); GL.glAttachShader(program, fragmentShader)
            GL.glLinkProgram(program)
            val linked = IntArray(1)
            GL.glGetProgramiv(program, GL.GL_LINK_STATUS, linked, 0)
            check(linked[0] == GL.GL_TRUE) { GL.glGetProgramInfoLog(program) }
            aPosition = GL.glGetAttribLocation(program, "aPosition")
            aUv = GL.glGetAttribLocation(program, "aUv")
            aClip = GL.glGetAttribLocation(program, "aClip")
            viewport = GL.glGetUniformLocation(program, "uViewport")
            check(aPosition >= 0 && aUv >= 0 && aClip >= 0 && viewport >= 0)
            GL.glUseProgram(program)
            GL.glUniform1i(GL.glGetUniformLocation(program, "uTexture"), 0)
            GL.glEnable(GL.GL_BLEND)
            GL.glBlendFunc(GL.GL_ONE, GL.GL_ONE_MINUS_SRC_ALPHA)
            GL.glClearColor(0f, 0f, 0f, 0f)
            // Only actual independent clear SurfaceView producers are eligible.
            // A TextureView/pbuffer/ImageReader is not physical display evidence.
            if(presentationEligible && surface!=null && recording){
                val extensions=EGL14.eglQueryString(display,EGL14.EGL_EXTENSIONS)?.split(' ').orEmpty()
                if("EGL_ANDROID_get_frame_timestamps" in extensions &&
                    EGL14.eglSurfaceAttrib(display,window,0x3430,EGL14.EGL_TRUE)){
                    if(app.grandvisor.tiled.NativeHotPath.overlayPresentation(0,0)==1L){
                        presentation=HudPresentationProbe(graphicsId,
                            nextId={app.grandvisor.tiled.NativeHotPath.overlayPresentation(1,0)},
                            query={id->app.grandvisor.tiled.NativeHotPath.overlayPresentation(2,id)})
                    }else EGL14.eglSurfaceAttrib(display,window,0x3430,EGL14.EGL_FALSE)
                }
                // Capability errors never contaminate the ordinary swap path.
                EGL14.eglGetError()
            }
            if(swappyActivity!=null && surface is android.view.Surface && !damageRequested)
                swappy=HudSwappy.open(swappyActivity,surface)
            }
        } catch (error: Exception) {
            try { close() } catch (retirement:Exception) {
                error.addSuppressed(retirement)
                throw HudEglInitializationRetirementFailure(error)
            }
            throw error
        }
    }
    private fun shader(type: Int, source: String): Int {
        val id = GL.glCreateShader(type)
        GL.glShaderSource(id, source); GL.glCompileShader(id)
        val status = IntArray(1)
        GL.glGetShaderiv(id, GL.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GL.GL_TRUE) {
            val message = GL.glGetShaderInfoLog(id)
            GL.glDeleteShader(id); error(message)
        }
        return id
    }
    private fun texture(asset: OverlaySpriteAsset, retained:OverlayRasterFrame): Int {
        textures[asset.damageId]?.let { return it.name }
        check(asset.bytes in 1..OVERLAY_SPRITE_BYTE_BUDGET)
        // Retire LRU entries BEFORE allocating the replacement. Logical
        // texture ownership never overshoots its byte or item limit.
        while (textures.size >= 128 || asset.bytes > OVERLAY_SPRITE_BYTE_BUDGET - bytes) {
            val iter = textures.entries.iterator()
            val entry = iter.next()
            textureId[0] = entry.value.name
            GL.glDeleteTextures(1, textureId, 0)
            legacyTopology = null
            bytes -= entry.value.bytes
            iter.remove()
        }
        textureId[0] = 0
        GL.glGenTextures(1, textureId, 0)
        val id = textureId[0]
        check(id != 0)
        var committed = false
        try {
            GL.glBindTexture(GL.GL_TEXTURE_2D, id)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GL.GL_TEXTURE_2D, 0, retained.bitmap(asset), 0)
            check(GL.glGetError() == GL.GL_NO_ERROR) { "Overlay texture upload failed" }
            textures[asset.damageId] = Texture(id, asset.bytes)
            bytes += asset.bytes
            if (recording) peakLogicalTextureBytes = maxOf(peakLogicalTextureBytes, logicalTextureBytes)
            uploads++
            asset.recordUpload(PlanA2ActivationEvidence.Metric.HUD_STANDALONE_UPLOAD_BYTES)
            committed = true
            return id
        } finally {
            if (!committed) {
                textureId[0] = id
                GL.glDeleteTextures(1, textureId, 0)
            }
        }
    }
    private fun clearIndividualTextures() {
        legacyTopology = null
        textures.values.forEach { textureId[0] = it.name; GL.glDeleteTextures(1, textureId, 0) }
        textures.clear(); bytes = 0L
    }
    private fun clearAtlas() {
        residentTopology = null
        refusedAtlas = null
        atlasRevision++
        if (atlasTexture != 0) {
            textureId[0] = atlasTexture; GL.glDeleteTextures(1, textureId, 0)
        }
        atlasTexture = 0; atlasSide = 0; atlasRegions.clear()
    }
    // Edge extrusion makes bilinear sampling equivalent to CLAMP_TO_EDGE
    // even when transformed markers share one texture. Only one temporary
    // padded bitmap exists at a time; release immediately after GL upload.
    private fun uploadAtlasAsset(asset: OverlaySpriteAsset, region: OverlayAtlasRegion, retained:OverlayRasterFrame) {
        val source = retained.bitmap(asset)
        val w = asset.width; val h = asset.height
        val scratchBytes = (w+2L)*(h+2L)*4L
        check(scratchBytes <= OVERLAY_SPRITE_BYTE_BUDGET)
        val padded = Bitmap.createBitmap(w+2,h+2,Bitmap.Config.ARGB_8888)
        try {
            if (recording) peakUploadScratchBytes = maxOf(peakUploadScratchBytes, padded.allocationByteCount.toLong())
            val canvas = Canvas(padded)
            val sx = intArrayOf(0,0,w-1); val ex = intArrayOf(1,w,w)
            val sy = intArrayOf(0,0,h-1); val ey = intArrayOf(1,h,h)
            val dx = intArrayOf(0,1,w+1); val dex = intArrayOf(1,w+1,w+2)
            val dy = intArrayOf(0,1,h+1); val dey = intArrayOf(1,h+1,h+2)
            for (i in 0..2) for (j in 0..2)
                canvas.drawBitmap(source, Rect(sx[i],sy[j],ex[i],ey[j]),
                    Rect(dx[i],dy[j],dex[i],dey[j]), null)
            GLUtils.texSubImage2D(GL.GL_TEXTURE_2D,0,region.x-1,region.y-1,padded)
            check(GL.glGetError() == GL.GL_NO_ERROR) { "Overlay atlas upload failed" }
            uploads++
            asset.recordUpload(PlanA2ActivationEvidence.Metric.HUD_ATLAS_UPLOAD_BYTES,
                padded.width.toLong()*padded.height*4)
        } finally { padded.recycle() }
    }
    private fun prepareAtlas(frame: OverlaySpriteFrame, retained:OverlayRasterFrame): Boolean {
        if (!atlasRequested || frame.sprites.isEmpty()) return false
        val topology = OverlaySpriteTopology.of(frame.sprites)
        if (topology != null && topology === refusedAtlas) return false
        if (atlasTexture != 0 && (topology != null && topology === residentTopology ||
                frame.sprites.all { atlasRegions.containsKey(it.asset.damageId) })) {
            residentTopology = topology
            return true
        }
        residentTopology = null
        val assets = frame.sprites.map { it.asset }.distinct()
        // Telemetry often replaces a texture with an equal-sized one. Reuse
        // obsolete slots without reallocating/reuploading unchanged assets.
        if(atlasTexture!=0) {
            val needed=assets.mapTo(HashSet()) { it.damageId }
            val free=atlasRegions.entries.filter{it.key !in needed}.toMutableList()
            val replacements=ArrayList<Triple<Long,OverlaySpriteAsset,OverlayAtlasRegion>>()
            var fits=true
            for(asset in assets) if(asset.damageId !in atlasRegions) {
                val index=free.indexOfFirst{it.value.width==asset.width&&it.value.height==asset.height}
                if(index<0){fits=false;break}
                val old=free.removeAt(index)
                replacements+=Triple(old.key,asset,old.value)
            }
            if(fits) {
                try {
                    GL.glBindTexture(GL.GL_TEXTURE_2D,atlasTexture)
                    for((old,new,region) in replacements) {
                        uploadAtlasAsset(new,region,retained)
                        atlasRegions.remove(old);atlasRegions[new.damageId]=region
                        atlasRevision++
                        incrementalUploads++
                    }
                    residentTopology = topology
                    return true
                }catch(error:Exception) {
                    clearAtlas()
                    repeat(8){GL.glGetError()}
                }
            }
        }
        val maxSide = IntArray(1)
        GL.glGetIntegerv(GL.GL_MAX_TEXTURE_SIZE,maxSide,0)
        val layout = OverlayAtlasLayout.pack(assets.map { it.width to it.height }, minOf(1024,maxSide[0]))
        // Never retain individual textures and atlas simultaneously. Repack only
        // when membership changes; high-churn tower contents may be worse and
        // must be measured separately. A packing miss safely uses legacy sprites.
        clearAtlas()
        if (layout == null) {
            if (maxSide[0] > 0) refusedAtlas = topology
            return false
        }
        clearIndividualTextures()
        try {
            textureId[0] = 0
            GL.glGenTextures(1,textureId,0); atlasTexture = textureId[0]
            check(atlasTexture != 0)
            GL.glBindTexture(GL.GL_TEXTURE_2D,atlasTexture)
            GL.glTexParameteri(GL.GL_TEXTURE_2D,GL.GL_TEXTURE_MIN_FILTER,GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D,GL.GL_TEXTURE_MAG_FILTER,GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D,GL.GL_TEXTURE_WRAP_S,GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D,GL.GL_TEXTURE_WRAP_T,GL.GL_CLAMP_TO_EDGE)
            GL.glTexImage2D(GL.GL_TEXTURE_2D,0,GL.GL_RGBA,layout.side,layout.side,0,GL.GL_RGBA,GL.GL_UNSIGNED_BYTE,null)
            check(GL.glGetError() == GL.GL_NO_ERROR)
            atlasSide = layout.side
            if (recording) peakLogicalTextureBytes = maxOf(peakLogicalTextureBytes, logicalTextureBytes)
            assets.forEachIndexed { index, asset ->
                val region = layout.regions[index]
                uploadAtlasAsset(asset,region,retained)
                atlasRegions[asset.damageId] = region
            }
            residentTopology = topology
            return true
        } catch (error: Exception) {
            clearAtlas()
            repeat(8) { if (GL.glGetError() == GL.GL_NO_ERROR) return false }
            return false
        }
    }
    private fun beginDamage(frame:OverlaySpriteFrame) {
        lastUsedDamage=false; pendingDamage=null
        val history=damageHistory ?: return
        GL.glDisable(GL.GL_SCISSOR_TEST)
        if(!damageAvailable) return
        val age=if(EGL14.eglQuerySurface(display,window,0x313D,bufferAge,0)) bufferAge[0]
            else { EGL14.eglGetError(); 0 }
        val plan=history.plan(frame.sprites.map { HudDamageSprite(it.asset.damageId,it.x,it.y,
            it.asset.width*it.scaleX,it.asset.height*it.scaleY,it.rotationDegrees,
            it.clip?.let { c -> HudDamageClip(c.left,c.top,c.right,c.bottom) }) },frame.width,frame.height,age)
        pendingDamage=plan
        val rect=plan.repaint
        if(rect.area >= frame.width.toLong()*frame.height) return
        val (x,y,w,h)=rect.egl(frame.height)
        val status=app.grandvisor.tiled.NativeHotPath.overlayDamage(false,x,y,w,h)
        if(status!=1) {
            EGL14.eglGetError(); damageAvailable=false; history.reset(); pendingDamage=null
            return
        }
        GL.glEnable(GL.GL_SCISSOR_TEST); GL.glScissor(x,y,w,h)
        lastUsedDamage=true
    }
    /** Same six vertices and VBO capacity as the baseline. Pure translations
     * update just x/y. UV and full-panel clip occupy the remaining VBO region. */
    private fun bindTranslationGeometry(frame: OverlaySpriteFrame, dirty: IntRange?) {
        val positionCapacityBytes = OVERLAY_MAX_PLACEMENTS * 6 * 2 * 4
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, legacyVbo)
        if (splitStaticCount < frame.sprites.size) {
            vertices.clear()
            val start = splitStaticCount
            for (slot in start until frame.sprites.size) {
                for (corner in 0 until 6) {
                    val u = if (corner == 1 || corner == 4 || corner == 5) 1f else 0f
                    val v = if (corner == 2 || corner == 3 || corner == 5) 1f else 0f
                    vertices.put(u).put(v).put(0f).put(0f).put(1f).put(1f)
                }
            }
            val bytes = vertices.position() * 4
            vertices.flip()
            GL.glBufferSubData(GL.GL_ARRAY_BUFFER, positionCapacityBytes + start * 6 * 24, bytes, vertices)
            geometryUploadBytes += bytes
            splitStaticCount = frame.sprites.size
        }
        if (dirty != null) {
            vertices.clear()
            for (index in dirty) {
                val p = frame.sprites[index]
                val x2 = p.x + p.asset.width
                val y2 = p.y + p.asset.height
                vertices.put(p.x).put(p.y).put(x2).put(p.y).put(p.x).put(y2)
                vertices.put(p.x).put(y2).put(x2).put(p.y).put(x2).put(y2)
            }
            val bytes = vertices.position() * 4
            vertices.flip()
            GL.glBufferSubData(GL.GL_ARRAY_BUFFER, dirty.first * 48, bytes, vertices)
            geometryUploadBytes += bytes
        }
        GL.glVertexAttribPointer(aPosition, 2, GL.GL_FLOAT, false, 8, 0)
        GL.glVertexAttribPointer(aUv, 2, GL.GL_FLOAT, false, 24, positionCapacityBytes)
        GL.glVertexAttribPointer(aClip, 4, GL.GL_FLOAT, false, 24, positionCapacityBytes + 8)
    }

    fun draw(frame: OverlaySpriteFrame, swap: Boolean = true, retained:OverlayRasterFrame?=null) {
        if(retained==null) {
            OverlayRasterFrame.acquire(frame).use{draw(frame,swap,it)}
            return
        }
        check(retained.frame===frame)
        check(!closed && frame.ready)
        lastUsedNativeHud=false
        lastUsedAtlas=false;lastUsedInstancing=false;lastUsedDamage=false;lastUsedSwappy=false
        nativeHud?.let{renderer->
            lastDrawCalls=renderer.draw(frame,retained)
            uploads+=renderer.lastUploads
            lastUsedNativeHud=true
            if(swap)swap()
            return
        }
        GL.glViewport(0, 0, frame.width, frame.height)
        beginDamage(frame)
        GL.glClear(GL.GL_COLOR_BUFFER_BIT)
        GL.glUseProgram(program)
        GL.glUniform2f(viewport, frame.width.toFloat(), frame.height.toFloat())
        GL.glActiveTexture(GL.GL_TEXTURE0)
        check(frame.sprites.size <= OVERLAY_MAX_PLACEMENTS)
        lastDrawCalls = 0
        lastSplitGeometry = false
        lastUsedAtlas = prepareAtlas(frame,retained)
        lastUsedInstancing = false
        val instanceRenderer=instanced
        if(lastUsedAtlas && instanceRenderer!=null) {
            // If an ES3 draw fails, redraw the complete frame using the original
            // atlas shader. The device is not counted as instanced thereafter.
            try {
                instanceRenderer.draw(frame,atlasTexture,atlasSide,atlasRegions,atlasRevision)
                lastUsedInstancing=true
                lastDrawCalls=1
            } catch (failure:Exception) {
                instanceRenderer.close(); instanced=null
                repeat(8) { GL.glGetError() }
                GL.glClear(GL.GL_COLOR_BUFFER_BIT)
                GL.glUseProgram(program)
            }
            if(lastUsedInstancing) {
                legacyDelta.invalidate()
                if(swap) swap()
                return
            }
        }
        instanced?.invalidateGeometry()
        GL.glUseProgram(program)
        GL.glEnableVertexAttribArray(aPosition); GL.glEnableVertexAttribArray(aUv);GL.glEnableVertexAttribArray(aClip)
        val split = translationGeometry && !lastUsedAtlas && legacyVbo != 0 && frame.sprites.all {
            it.scaleX == 1f && it.scaleY == 1f && it.rotationDegrees == 0f && it.clip == null
        }
        val rev = if (split) -2L else if (lastUsedAtlas) atlasRevision else -1L
        if (!split) splitStaticCount = 0
        try {
        val dirty=legacyDelta.changed(frame.sprites,frame.width,frame.height,rev)
        vertices.clear()
        if(!split && dirty!=null){
        vertices.position(dirty.first*48)
        for (index in dirty) {
            val sprite=frame.sprites[index]
            var x = sprite.x; var y = sprite.y
            val angle = if(sprite.rotationDegrees==0f)0.0 else Math.toRadians(sprite.rotationDegrees.toDouble())
            val c = if(angle==0.0)1f else kotlin.math.cos(angle).toFloat()
            val s = if(angle==0.0)0f else kotlin.math.sin(angle).toFloat()
            var w = sprite.asset.width * sprite.scaleX; var h = sprite.asset.height * sprite.scaleY
            val region = if (lastUsedAtlas) checkNotNull(atlasRegions[sprite.asset.damageId]) else null
            var u0 = region?.let { it.x.toFloat()/atlasSide } ?: 0f
            var v0 = region?.let { it.y.toFloat()/atlasSide } ?: 0f
            var u1 = region?.let { (it.x+it.width).toFloat()/atlasSide } ?: 1f
            var v1 = region?.let { (it.y+it.height).toFloat()/atlasSide } ?: 1f
            val clip=sprite.clip
            val cl=(clip?.left?:0f)/frame.width
            val ct=(clip?.top?:0f)/frame.height
            val cr=(clip?.right?:frame.width.toFloat())/frame.width
            val cb=(clip?.bottom?:frame.height.toFloat())/frame.height
            val ux = w * c; val uy = w * s; val vx = -h * s; val vy = h * c
            fun vertex(px:Float,py:Float,u:Float,v:Float){
                vertices.put(px).put(py).put(u).put(v).put(cl).put(ct).put(cr).put(cb)
            }
            vertex(x,y,u0,v0)
            vertex(x+ux,y+uy,u1,v0)
            vertex(x+vx,y+vy,u0,v1)
            vertex(x+vx,y+vy,u0,v1)
            vertex(x+ux,y+uy,u1,v0)
            vertex(x+ux+vx,y+uy+vy,u1,v1)
        }
        }
        if (frame.sprites.isNotEmpty()) {
            if (split) {
                bindTranslationGeometry(frame, dirty)
                lastSplitGeometry = true
            } else if(legacyVbo!=0) {
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER,legacyVbo)
                if(dirty!=null){
                    val start=dirty.first*48
                    val end=(dirty.last+1)*48
                    vertices.limit(end);vertices.position(start)
                    val used=(end-start)*4
                    GL.glBufferSubData(GL.GL_ARRAY_BUFFER,start*4,used,vertices)
                    geometryUploadBytes+=used.toLong()
                }
                GL.glVertexAttribPointer(aPosition,2,GL.GL_FLOAT,false,32,0)
                GL.glVertexAttribPointer(aUv,2,GL.GL_FLOAT,false,32,8)
                GL.glVertexAttribPointer(aClip,4,GL.GL_FLOAT,false,32,16)
            } else {
                vertices.limit(frame.sprites.size*48)
                vertices.position(0)
                GL.glVertexAttribPointer(aPosition, 2, GL.GL_FLOAT, false, 32, vertices)
                vertices.position(2)
                GL.glVertexAttribPointer(aUv, 2, GL.GL_FLOAT, false, 32, vertices)
                vertices.position(4)
                GL.glVertexAttribPointer(aClip, 4, GL.GL_FLOAT, false, 32, vertices)
            }
            // Never regroup non-adjacent sprites: overlapping premultiplied
            // translucent markers must keep the original painter order.
            if (lastUsedAtlas) {
                GL.glBindTexture(GL.GL_TEXTURE_2D, atlasTexture)
                GL.glDrawArrays(GL.GL_TRIANGLES, 0, frame.sprites.size * 6)
                lastDrawCalls = 1
            } else {
                val topology = OverlaySpriteTopology.of(frame.sprites)
                if (topology == null || topology !== legacyTopology) {
                    legacyTopology = null
                    textureRunBuilds++
                    runCount = 0
                    var first = 0
                    while (first < frame.sprites.size) {
                        val asset = frame.sprites[first].asset
                        var end = first + 1
                        while (end < frame.sprites.size && frame.sprites[end].asset === asset) end++
                        runTextures[runCount] = texture(asset, retained)
                        runEnds[runCount++] = end
                        first = end
                    }
                    legacyTopology = topology
                }
                var first = 0
                for (run in 0 until runCount) {
                    val end = runEnds[run]
                    GL.glBindTexture(GL.GL_TEXTURE_2D, runTextures[run])
                    GL.glDrawArrays(GL.GL_TRIANGLES, first * 6, (end - first) * 6)
                    lastDrawCalls++
                    first = end
                }
            }
        }
        } finally {
            GL.glDisableVertexAttribArray(aPosition); GL.glDisableVertexAttribArray(aUv);GL.glDisableVertexAttribArray(aClip)
            if(legacyVbo!=0) GL.glBindBuffer(GL.GL_ARRAY_BUFFER,0)
        }
        check(GL.glGetError() == GL.GL_NO_ERROR) { "Overlay GLES draw failed" }
        legacyDelta.commit(frame.sprites,frame.width,frame.height,rev)
        if (swap) swap()
    }

    fun swap(stamp:HudFrameStamp?=null) {
        check(!closed)
        val plan=pendingDamage
        lastUsedSwappy=false
        val pacing=swappy
        fenceProbe?.beforeSwap()
        val presentId=if(lastDrawCalls>0)presentation?.beforeSwap() else null
        try {
        if(pacing!=null) {
            check(pacing.swap()) { "HUD Swappy swap failed" }
            lastUsedSwappy=true
        } else if(lastUsedDamage && plan!=null) {
            val (x,y,w,h)=plan.repaint.egl(plan.height)
            // A failed damage swap cannot be retried as a second ordinary swap;
            // the worker's established fallback retires this EGL owner.
            check(app.grandvisor.tiled.NativeHotPath.overlayDamage(true,x,y,w,h)==1) { "HUD damage swap failed" }
        } else check(EGL14.eglSwapBuffers(display, window))
        plan?.let { damageHistory?.committed(it) }
        presentation?.afterSwap(presentId,stamp)
        fenceProbe?.poll()
        }catch(error:Throwable){
            damageHistory?.reset();lastUsedDamage=false
            presentation?.failedSwap()
            throw error
        }finally{pendingDamage=null}
    }
    /** Retire hidden glyph textures on the EGL owner; no new surface,
     * decoder or additional graphics allocation. A later draw uploads again. */
    fun trimHidden(){
        check(!closed)
        nativeHud?.let{it.trimHidden();return}
        clearIndividualTextures();clearAtlas()
        legacyDelta.invalidate();instanced?.invalidateGeometry()
        damageHistory?.reset();pendingDamage=null
        check(GL.glGetError()==GL.GL_NO_ERROR)
    }
    internal val geometryVboActive get()=legacyVbo!=0

    override fun close() {
        if (closed) return
        closed = true
        graphics.beginRetirement(graphicsId)
        val steps=app.grandvisor.scene.SceneReleaseSteps { name,error ->
            android.util.Log.w("PitwallGraphics","HUD_RELEASE_FAILED step=$name type=${error.javaClass.simpleName}")
        }
        steps.run("swappy") { swappy?.close() }; swappy=null
        var current=false
        var nativeRetired=nativeHud==null
        var contextDestroyed=false
        if(context!=EGL14.EGL_NO_CONTEXT && window!=EGL14.EGL_NO_SURFACE)
            steps.run("make-current") { check(EGL14.eglMakeCurrent(display,window,window,context));current=true }
        if(current) {
            val nativeOwner=nativeHud
            if(nativeOwner!=null){
                nativeRetired=runCatching{nativeOwner.retire()}.getOrDefault(false)
                if(!nativeRetired)android.util.Log.w("GrandVisorA3HUD","HUD_GLES retirement=DEFERRED_TO_EGL_CONTEXT_DESTROY")
            }
            steps.run("presentation") {
                presentation?.close()
                if(presentation!=null)EGL14.eglSurfaceAttrib(display,window,0x3430,EGL14.EGL_FALSE)
            };presentation=null
            steps.run("fence") { fenceProbe?.close() };fenceProbe=null
            steps.run("textures") { clearIndividualTextures() }
            steps.run("atlas") { clearAtlas() }
            steps.run("instancing") { instanced?.close() };instanced=null
            steps.run("vbo") { if(legacyVbo!=0) GL.glDeleteBuffers(1,intArrayOf(legacyVbo),0) }
            legacyDelta.invalidate()
            steps.run("program") { if(program!=0) GL.glDeleteProgram(program) }
            steps.run("vertex-shader") { if(vertexShader!=0) GL.glDeleteShader(vertexShader) }
            steps.run("fragment-shader") { if(fragmentShader!=0) GL.glDeleteShader(fragmentShader) }
            steps.run("gl-status") { check(GL.glGetError()==GL.GL_NO_ERROR) }
        }
        steps.run("unbind") { check(EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)) }
        steps.run("window") { if(window!=EGL14.EGL_NO_SURFACE) check(EGL14.eglDestroySurface(display,window)) }
        steps.run("context") {
            if(context!=EGL14.EGL_NO_CONTEXT){
                check(EGL14.eglDestroyContext(display,context));contextDestroyed=true;context=EGL14.EGL_NO_CONTEXT
            } else contextDestroyed=true
        }
        if(!nativeRetired&&contextDestroyed){
            steps.run("native-hud-context-release"){
                check(nativeHud?.abandonAfterContextDestroyed()==true)
                nativeRetired=true
            }
        }
        if(nativeRetired)nativeHud=null
        steps.run("egl-thread") { check(EGL14.eglReleaseThread()) }
        steps.run("display") { lease.close() }
        graphics.remove(graphicsId,steps.failedCount)
        if(steps.failedCount==0)OverlayGpuAdmission.release(gpuAdmission)
        check(steps.failedCount==0) { "Unverified HUD EGL retirement" }
    }
}

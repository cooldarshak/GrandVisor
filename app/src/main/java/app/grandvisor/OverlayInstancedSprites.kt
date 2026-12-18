package app.grandvisor

import android.opengl.GLES30 as GL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Candidate-only ES3 instance stream. One 56-byte transform/UV/clip record per
 * sprite, no static quad buffer, no per-sprite draw or painter reordering. */
internal class OverlayInstancedSprites private constructor(
    private val program: Int, private val buffer: Int, private val origin: Int,
    private val axes: Int, private val uv: Int, private val clip: Int,private val viewport: Int
) : AutoCloseable {
    private val data = ByteBuffer.allocateDirect(OVERLAY_MAX_PLACEMENTS * 56)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val attributes = intArrayOf(origin, axes, uv,clip)
    private val counts = intArrayOf(2, 4, 4,4)
    private val offsets = intArrayOf(0, 8, 24,40)
    private val delta=OverlayGeometryDelta<OverlaySpritePlacement>()

    fun draw(frame: OverlaySpriteFrame, texture: Int, side: Int,
        regions: Map<Long, OverlayAtlasRegion>,atlasRevision:Long) {
        check(frame.sprites.size <= OVERLAY_MAX_PLACEMENTS && side > 0)
        val dirty=delta.changed(frame.sprites,frame.width,frame.height,atlasRevision)
        data.clear()
        if(dirty!=null){
        data.position(dirty.first*14)
        for(index in dirty){
            val sprite=frame.sprites[index]
            val region = checkNotNull(regions[sprite.asset.damageId])
            val angle = if(sprite.rotationDegrees==0f)0.0 else Math.toRadians(sprite.rotationDegrees.toDouble())
            val c = if(angle==0.0)1f else kotlin.math.cos(angle).toFloat()
            val s = if(angle==0.0)0f else kotlin.math.sin(angle).toFloat()
            var x=sprite.x; var y=sprite.y
            var w = sprite.asset.width * sprite.scaleX; var h = sprite.asset.height * sprite.scaleY
            var u0=region.x.toFloat()/side; var v0=region.y.toFloat()/side
            var u1=(region.x+region.width).toFloat()/side; var v1=(region.y+region.height).toFloat()/side
            data.put(x).put(y).put(w*c).put(w*s).put(-h*s).put(h*c)
            data.put(u0).put(v0).put(u1).put(v1)
            val cRect=sprite.clip
            data.put((cRect?.left?:0f)/frame.width).put((cRect?.top?:0f)/frame.height)
                .put((cRect?.right?:frame.width.toFloat())/frame.width)
                .put((cRect?.bottom?:frame.height.toFloat())/frame.height)
        }
        }
        GL.glUseProgram(program)
        GL.glUniform2f(viewport,frame.width.toFloat(),frame.height.toFloat())
        GL.glActiveTexture(GL.GL_TEXTURE0); GL.glBindTexture(GL.GL_TEXTURE_2D,texture)
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER,buffer)
        try {
            if(dirty!=null){
                val start=dirty.first*14
                val end=(dirty.last+1)*14
                data.limit(end);data.position(start)
                GL.glBufferSubData(GL.GL_ARRAY_BUFFER,start*4,(end-start)*4,data)
            }
            for (i in attributes.indices) {
                val index=attributes[i]
                GL.glEnableVertexAttribArray(index)
                GL.glVertexAttribPointer(index,counts[i],GL.GL_FLOAT,false,56,offsets[i])
                GL.glVertexAttribDivisor(index,1)
            }
            GL.glDrawArraysInstanced(GL.GL_TRIANGLES,0,6,frame.sprites.size)
            check(GL.glGetError()==GL.GL_NO_ERROR) { "Overlay instanced draw failed" }
            delta.commit(frame.sprites,frame.width,frame.height,atlasRevision)
        } finally {
            for (index in attributes) {
                GL.glVertexAttribDivisor(index,0); GL.glDisableVertexAttribArray(index)
            }
            GL.glBindBuffer(GL.GL_ARRAY_BUFFER,0)
        }
    }

    fun invalidateGeometry(){delta.invalidate()}
    override fun close() {
        delta.invalidate()
        GL.glDeleteBuffers(1,intArrayOf(buffer),0)
        GL.glDeleteProgram(program)
    }

    companion object {
        fun create(): OverlayInstancedSprites? {
            var vertex=0; var fragment=0; var program=0; var buffer=0
            fun compile(type:Int,source:String):Int {
                val shader=GL.glCreateShader(type)
                GL.glShaderSource(shader,source); GL.glCompileShader(shader)
                val status=IntArray(1); GL.glGetShaderiv(shader,GL.GL_COMPILE_STATUS,status,0)
                if(status[0]!=GL.GL_TRUE) {
                    GL.glDeleteShader(shader); error("HUD ES3 shader compilation failed")
                }
                return shader
            }
            try {
                vertex=compile(GL.GL_VERTEX_SHADER,"""
                    #version 300 es
                    in vec2 aOrigin;
                    in vec4 aAxes;
                    in vec4 aUvRect;
                    in vec4 aClip;
                    uniform vec2 uViewport;
                    out highp vec2 vUv;
                    out highp vec2 vPoint;
                    flat out highp vec4 vClip;
                    void main() {
                        int i=gl_VertexID;
                        vec2 q=vec2((i==1 || i==4 || i==5) ? 1.0 : 0.0,
                                    (i==2 || i==3 || i==5) ? 1.0 : 0.0);
                        vec2 p=aOrigin+q.x*aAxes.xy+q.y*aAxes.zw;
                        gl_Position=vec4(p.x/uViewport.x*2.0-1.0,1.0-p.y/uViewport.y*2.0,0.0,1.0);
                        vUv=mix(aUvRect.xy,aUvRect.zw,q);
                        vPoint=p/uViewport;vClip=aClip;
                    }
                """.trimIndent())
                fragment=compile(GL.GL_FRAGMENT_SHADER,"""
                    #version 300 es
                    precision mediump float;
                    uniform sampler2D uTexture;
                    in highp vec2 vUv;
                    out vec4 outColor;
                    in highp vec2 vPoint;
                    flat in highp vec4 vClip;
                    void main() {
                        if(vPoint.x<vClip.x || vPoint.y<vClip.y || vPoint.x>=vClip.z || vPoint.y>=vClip.w) discard;
                        outColor=texture(uTexture,vUv);
                    }
                """.trimIndent())
                program=GL.glCreateProgram()
                GL.glAttachShader(program,vertex); GL.glAttachShader(program,fragment); GL.glLinkProgram(program)
                val status=IntArray(1); GL.glGetProgramiv(program,GL.GL_LINK_STATUS,status,0)
                check(status[0]==GL.GL_TRUE)
                val origin=GL.glGetAttribLocation(program,"aOrigin")
                val axes=GL.glGetAttribLocation(program,"aAxes")
                val uv=GL.glGetAttribLocation(program,"aUvRect")
                val clip=GL.glGetAttribLocation(program,"aClip")
                val viewport=GL.glGetUniformLocation(program,"uViewport")
                check(minOf(origin,axes,uv,clip,viewport)>=0)
                GL.glUseProgram(program); GL.glUniform1i(GL.glGetUniformLocation(program,"uTexture"),0)
                val ids=IntArray(1); GL.glGenBuffers(1,ids,0); buffer=ids[0]
                check(buffer!=0)
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER,buffer)
                GL.glBufferData(GL.GL_ARRAY_BUFFER,OVERLAY_MAX_PLACEMENTS*56,null,GL.GL_STREAM_DRAW)
                GL.glBindBuffer(GL.GL_ARRAY_BUFFER,0)
                check(GL.glGetError()==GL.GL_NO_ERROR)
                return OverlayInstancedSprites(program,buffer,origin,axes,uv,clip,viewport)
            } catch (failure:Exception) {
                if(buffer!=0) GL.glDeleteBuffers(1,intArrayOf(buffer),0)
                if(program!=0) GL.glDeleteProgram(program)
                repeat(8) { if(GL.glGetError()==GL.GL_NO_ERROR) return null }
                return null
            } finally {
                if(vertex!=0) GL.glDeleteShader(vertex)
                if(fragment!=0) GL.glDeleteShader(fragment)
            }
        }
    }
}

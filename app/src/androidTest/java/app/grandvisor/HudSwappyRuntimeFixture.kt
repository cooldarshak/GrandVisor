package app.grandvisor

import android.app.Activity
import android.content.Intent
import android.graphics.PixelFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*

/** Actual clear display-window JNI lifecycle. Uses platform EGL directly so
 * the same test APK can verify the R8-minified bridge without debug classes. */
internal object HudSwappyRuntimeFixture {
    fun verify(instrumentation: android.app.Instrumentation = InstrumentationRegistry.getInstrumentation()) {
        assertEquals(BuildConfig.HUD_SWAPPY_PROOF,HudSwappy.packaged)
        if(!BuildConfig.HUD_SWAPPY_PROOF)return
        val activity=instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            repeat(2){generation->
                val ready=CountDownLatch(1)
                var window:Surface?=null
                lateinit var view:SurfaceView
                val root=activity.findViewById<FrameLayout>(android.R.id.content)
                instrumentation.runOnMainSync{
                    view=SurfaceView(activity).apply{
                        setZOrderOnTop(true)
                        holder.setFormat(PixelFormat.TRANSLUCENT)
                        holder.addCallback(object:SurfaceHolder.Callback{
                            override fun surfaceCreated(holder:SurfaceHolder)=Unit
                            override fun surfaceDestroyed(holder:SurfaceHolder)=Unit
                            override fun surfaceChanged(holder:SurfaceHolder,format:Int,width:Int,height:Int){
                                if(width==64&&height==64){window=holder.surface;ready.countDown()}
                            }
                        })
                    }
                    root.addView(view,FrameLayout.LayoutParams(64,64))
                }
                assertTrue("No clear window",ready.await(10,TimeUnit.SECONDS))
                val surface=checkNotNull(window)
                assertNull("Cannot admit without a current EGL drawable",HudSwappy.open(activity,surface))
                val task=FutureTask { verifyWindow(activity,surface,generation) }
                val thread=Thread(task,"hud-swappy-runtime-proof").apply{start()}
                try{task.get(30,TimeUnit.SECONDS)}finally{thread.join(1000)}
                instrumentation.runOnMainSync{root.removeView(view)}
            }
        }finally{instrumentation.runOnMainSync{activity.finish()}}
    }
    private fun verifyWindow(activity:Activity,surface:Surface,generation:Int){
        val display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertNotEquals(EGL14.EGL_NO_DISPLAY,display)
        assertTrue(EGL14.eglInitialize(display,IntArray(2),0,IntArray(2),0))
        var context=EGL14.EGL_NO_CONTEXT
        var window=EGL14.EGL_NO_SURFACE
        try {
            val attrs=intArrayOf(EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,
                EGL14.EGL_ALPHA_SIZE,8,EGL14.EGL_NONE)
            val configs=arrayOfNulls<EGLConfig>(1)
            val count=IntArray(1)
            assertTrue(EGL14.eglChooseConfig(display,attrs,0,configs,0,1,count,0)&&count[0]>0)
            val config=checkNotNull(configs[0])
            context=EGL14.eglCreateContext(display,config,EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE),0)
            assertNotEquals(EGL14.EGL_NO_CONTEXT,context)
            window=EGL14.eglCreateWindowSurface(display,config,surface,intArrayOf(EGL14.EGL_NONE),0)
            assertNotEquals(EGL14.EGL_NO_SURFACE,window)
            assertTrue(EGL14.eglMakeCurrent(display,window,window,context))
            val pacing=HudSwappy.open(activity,surface)
            if(pacing==null){
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                assertTrue(EGL14.eglSwapBuffers(display,window))
                android.util.Log.i("PitwallHudSwappy","SWAPPY_RUNTIME_UNSUPPORTED generation=$generation")
            }else{
                try{
                    assertNull("Second owner admitted",HudSwappy.open(activity,surface))
                    val wrong=FutureTask {
                        assertThrows(IllegalStateException::class.java){pacing.swap()}
                        assertThrows(IllegalStateException::class.java){pacing.close()}
                    }
                    Thread(wrong,"wrong-hud-swappy-owner").start()
                    wrong.get(5,TimeUnit.SECONDS)
                    repeat(3){
                        GLES20.glClearColor(0f,0f,0f,0f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                        assertTrue("Swappy JNI did not swap",pacing.swap())
                    }
                    assertTrue(EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT))
                    assertFalse("Unbound EGL drawable accepted",pacing.swap())
                    assertTrue(EGL14.eglMakeCurrent(display,window,window,context))
                    android.util.Log.i("PitwallHudSwappy","SWAPPY_RUNTIME_ACTIVE generation=$generation")
                }finally{pacing.close()}
                pacing.close()
            }
        }finally{
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window)
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(display)
        }
    }
}

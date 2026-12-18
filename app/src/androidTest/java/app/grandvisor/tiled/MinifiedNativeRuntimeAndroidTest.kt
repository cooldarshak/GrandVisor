package app.grandvisor.tiled

import android.os.Build
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs only after the full debug suite, with the proof-only minified target
 * installed under the exact same application/signing identity. */
@RunWith(AndroidJUnit4::class)
class MinifiedNativeRuntimeAndroidTest {
    @Test fun actualMinifiedTargetLoadsRustAndExecutesExactFloorLookup() =
        verifyMinifiedNativeRuntime(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation())
}

internal fun verifyMinifiedNativeRuntime(instrumentation: android.app.Instrumentation) {
        Log.i("PitwallMinifiedProof", "MINIFIED_NATIVE_RUNTIME_BEGIN")
        val context = instrumentation.targetContext
        assertEquals(0, context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE)
        app.grandvisor.R4UpgradeProof.verify(context)
        Log.i("PitwallMinifiedProof", "MINIFIED_NATIVE_RUNTIME_LOAD")
        assertTrue("Native library unavailable", NativeHotPath.available())
        Log.i("PitwallMinifiedProof", "MINIFIED_NATIVE_RUNTIME_FLOOR")
        val indices = IntArray(2)
        assertTrue("Native JNI descriptor or implementation failed",
            NativeHotPath.floorIndices(arrayOf(longArrayOf(10,20,20,90), longArrayOf(15,50)),
                intArrayOf(4,2), 20L, indices))
        assertArrayEquals(intArrayOf(2,0), indices)
        assertTrue(NativeHotPath.floorIndices(arrayOf(longArrayOf(10,20,20,90), longArrayOf(15,50)),
            intArrayOf(4,2), 9L, indices))
        assertArrayEquals(intArrayOf(-1,-1), indices)
        // Exercise additional real JNI families, including native memory ownership.
        val order = IntArray(3)
        assertTrue(NativeHotPath.rowOrder(intArrayOf(3,1,2),3,order))
        assertArrayEquals(intArrayOf(1,2,0),order)
        val scaled = LongArray(1)
        assertTrue(NativeHotPath.scaleUs(1_500_000L,90_000L,scaled))
        assertEquals(135_000L,scaled[0])
        val index = NativeHotPath.replayIndexCreate()
        assertTrue(index > 0)
        try {
            assertTrue(NativeHotPath.replayIndexMark(index,0L,0L))
            assertTrue(NativeHotPath.replayIndexMark(index,100L,24L))
            assertTrue(NativeHotPath.replayIndexMark(index,200L,48L))
            assertEquals(0L,NativeHotPath.replayIndexOffset(index,100L))
            assertEquals(24L,NativeHotPath.replayIndexOffset(index,150L))
            assertEquals(24L,NativeHotPath.replayIndexOffset(index,200L))
            assertEquals(48L,NativeHotPath.replayIndexOffset(index,201L))
        } finally { NativeHotPath.replayIndexClose(index) }
        // The debug test APK cannot link arbitrary obfuscated wrappers.
        // Exercise the preserved native ABI directly with deterministic release.
        val engine = Class.forName("app.grandvisor.tiled.NativeStitchingEngine",true,context.classLoader)
        fun native(name:String, vararg types:Class<*>) = engine.getDeclaredMethod(name,*types).apply { isAccessible=true }
        val allocate=native("nativeFragmentAllocate",Int::class.javaPrimitiveType!!)
        val view=native("nativeFragmentView",Long::class.javaPrimitiveType!!)
        val release=native("nativeFragmentRelease",Long::class.javaPrimitiveType!!)
        val id=allocate.invoke(null,32) as Long
        assertTrue(id>0)
        try {
            val buffer=view.invoke(null,id) as java.nio.ByteBuffer
            assertTrue(buffer.isDirect)
            assertEquals(32,buffer.capacity())
            for(i in 0 until 32) buffer.put(i,i.toByte())
            val compare=native("nativeFragmentMatches",java.nio.ByteBuffer::class.java,ByteArray::class.java)
            assertEquals(1,compare.invoke(null,buffer,ByteArray(32){it.toByte()}))
        } finally { assertEquals(1L,release.invoke(null,id)) }
        // The manifest uses a reflective class name, not a typed reference.
        val pm = context.packageManager
        val application = pm.getApplicationInfo(context.packageName,android.content.pm.PackageManager.GET_META_DATA)
        val providerName = requireNotNull(application.metaData.getString("com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME"))
        assertEquals("app.grandvisor.cast.CastOptionsProvider",providerName)
        val provider = Class.forName(providerName,true,context.classLoader).getDeclaredConstructor().newInstance()
            as com.google.android.gms.cast.framework.OptionsProvider
        val options = provider.getCastOptions(context)
        assertTrue(options.receiverApplicationId.isNotBlank())
        assertEquals("app.grandvisor",context.packageName)
        assertEquals(31,application.minSdkVersion)
        assertEquals(36,application.targetSdkVersion)
        app.grandvisor.HudSwappyRuntimeFixture.verify(instrumentation)
        Log.i("PitwallMinifiedProof", "MINIFIED_NATIVE_RUNTIME_OK abi=${Build.SUPPORTED_ABIS.firstOrNull()} process64=${Process.is64Bit()}")
}

package app.grandvisor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.grandvisor.tiled.PlanRRangeReader
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33])
class CameraTransportTest {
    private val uri=Uri.parse("https://media.example/segment.m4s")
    private val requests=mutableListOf<DataSpec>()
    private val data=ByteBuffer.allocate(16092).apply {
        putInt(84).putInt(0x6d6f6f66)
        putInt(76).putInt(0x74726166)
        putInt(16).putInt(0x74666864).putInt(0x020000).putInt(1)
        putInt(52).putInt(0x7472756e).putInt(0x601).putInt(4).putInt(92)
        repeat(4) { putInt(4000).putInt((it%2)*65536) }
        putInt(16008).putInt(0x6d646174)
    }.array()
    private var closed=0
    private fun source(change:Boolean=false, ignore:Boolean=false)=DataSource.Factory {
        object:DataSource,PlanRHttpStatus {
            lateinit var request:DataSpec
            var at=0
            var end=0
            override fun open(dataSpec:DataSpec):Long {
                requests.add(dataSpec)
                request=dataSpec
                at=request.position.toInt()
                end=if (request.length<0) data.size else at+request.length.toInt()
                return (end-at).toLong()
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
                if (at==end) return C.RESULT_END_OF_INPUT
                val n=minOf(311,length,end-at)
                data.copyInto(buffer,offset,at,at+n)
                at+=n
                return n
            }
            override fun planRResponseCode()=if (ignore || request.length<0) 200 else 206
            override fun getResponseHeaders()=buildMap<String,List<String>> {
                put("Content-Length",listOf((end-request.position).toString()))
                put("ETag",listOf(if (change && request.position!=0L) "\"other\"" else "\"one\""))
                if (request.length>=0)
                    put("Content-Range",listOf("bytes ${request.position}-${end-1}/${data.size}"))
            }
            override fun getUri()=this@CameraTransportTest.uri
            override fun addTransferListener(transferListener:TransferListener) {}
            override fun close() { closed++ }
        }
    }
    @Test fun suiteNeverWritesDirectorOrPreparationOverridesToPreferences() {
        val context=org.robolectric.RuntimeEnvironment.getApplication()
        val settings=Settings(context)
        settings.updateDirectorMode(DirectorMode.SHADOW)
        settings.updateDirectorView(DirectorView.BATTLE_PAIR,false)
        settings.updateCameraLevel(CameraLevel.METADATA)
        settings.cameraTestMode=DirectorMode.OFF
        assertEquals(DirectorMode.OFF,settings.directorMode)
        settings.cameraTestMode=DirectorMode.AUTO
        assertEquals(DirectorView.entries.toSet(),settings.directorViews)
        assertEquals(CameraLevel.MOVING,settings.cameraLevel)
        val restarted=Settings(context)
        assertEquals(DirectorMode.SHADOW,restarted.directorMode)
        assertFalse(DirectorView.BATTLE_PAIR in restarted.directorViews)
        settings.cameraTestMode=null
        assertEquals(restarted.directorViews,settings.directorViews)
        assertEquals(CameraLevel.METADATA,settings.cameraLevel)
    }
    @Test fun ordinaryMeasuresWindowAndEofOnTheSameGet() {
        val result=PlanRRangeReader.checkCamera(source(),uri,0,4000,true){true}
        assertTrue(result,result.startsWith("FULL_VERIFIED"))
        assertTrue(result,result.contains("windowEnd=8092"))
        assertTrue(result,result.contains("pairBytesMs=") && result.contains("motion=UNVERIFIED"))
        assertEquals(-1L,requests.single().length)
        assertEquals(1,closed)
    }
    @Test fun exactRangeBindsTagAndDoesNotRetryDifferentEntity() {
        val result=PlanRRangeReader.checkCamera(source(),uri,2000,4000,false){true}
        assertTrue(result,result.startsWith("RANGE_VERIFIED"))
        assertEquals(8092L,requests.last().position)
        assertEquals(8000L,requests.last().length)
        assertEquals("\"one\"",requests.last().httpRequestHeaders["If-Range"])
        assertEquals(2,closed)
        assertEquals("ENTITY_OR_EXTENT_MISMATCH",
            PlanRRangeReader.checkCamera(source(change=true),uri,2000,4000,false){true})
        assertEquals(4,closed)
        assertEquals("RANGE_IGNORED",
            PlanRRangeReader.checkCamera(source(ignore=true),uri,2000,4000,false){true})
        assertEquals(5,closed)
    }
    @Test fun ordinaryProbeReportsWhichDeliveryPhaseWasInvalidated() {
        assertEquals("STALE phase=GET_BODY",
            PlanRRangeReader.checkCamera(source(),uri,0,4000,true){requests.isEmpty()})
        assertEquals(1,requests.size)
        assertEquals(1,closed)
    }

    @Test fun staleSelectionCannotFetchSecondPart() {
        assertEquals("STALE phase=AFTER_PREFIX",PlanRRangeReader.checkCamera(source(),uri,0,4000,false){requests.isEmpty()})
        assertEquals(1,closed)
        assertEquals("UNSUPPORTED_URI",
            PlanRRangeReader.checkCamera(source(),Uri.parse("http://media.example/"),0,4000,false){true})
        assertEquals(1,requests.size)
    }
}

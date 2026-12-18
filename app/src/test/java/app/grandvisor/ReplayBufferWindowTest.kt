package app.grandvisor

import java.io.File
import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplayBufferWindowTest {
    private val clip = File("src/androidTest/assets/single-feed-motion.mp4")

    @Test fun clockedPublicationUsesActualOffsetsAndBlocksUntilMediaExists() {
        val index=ReplayBufferWindow.inspect(clip,40)
        val schedule=ReplayPublication(index)
        assertEquals(64,schedule.scheduleSha256.length)
        assertEquals(schedule.scheduleSha256,ReplayPublication(index).scheduleSha256)
        assertTrue(schedule.durationUs>=2_000_000L)
        PlanA25LoopbackOrigin(clip,false,0,PlanA25LoopbackOrigin.FaultMode.NONE).use { server ->
            server.publication=schedule
            val connection=java.net.URL(server.url).openConnection()
            connection.readTimeout=7000
            connection.getInputStream().use { input ->
                val head=ByteArray(7000)
                java.io.DataInputStream(input).readFully(head)
                assertFalse(schedule.afterFinalRelease(System.nanoTime()))
                server.outputAdvanced()
                assertArrayEquals(clip.readBytes(),head+input.readBytes())
                assertTrue(schedule.afterFinalRelease(System.nanoTime()))
            }
        }
        val receipt=schedule.receipt()
        assertEquals(schedule.mediaBytes,receipt[0])
        assertTrue(receipt[1]>0 && receipt[2]>0 && receipt[3] in 0 until schedule.durationUs)
        assertTrue(receipt[4]>=schedule.durationUs)
    }

    @Test fun clockedPrefixExcludesReplaysAndHoles() {
        val index=ReplayBufferWindow.inspect(clip,40)
        val schedule=ReplayPublication(index)
        schedule.delivered(index.start()+100,250)
        schedule.delivered(index.start()+100,250)
        assertEquals(0L,schedule.receipt()[0])
        schedule.delivered(index.start(),100)
        assertEquals(350L,schedule.receipt()[0])
        index.ends()[1]=index.ends()[0]
        assertThrows(IllegalArgumentException::class.java){ReplayPublication(index)}
    }

    @Test fun sampleEndsMatchDemuxedPacketsAndKeepDecodeOrder() {
        val index = ReplayBufferWindow.inspect(clip, 40)
        assertEquals(1323L, index.start())
        assertArrayEquals(longArrayOf(6939, 10022, 11708), index.ends().take(3).toLongArray())
        assertArrayEquals(longArrayOf(0, 200000, 100000), index.times().take(3).toLongArray())
        assertEquals(clip.length(), index.ends().last())
        assertThrows(IOException::class.java) { ReplayBufferWindow.inspect(clip, 41) }
    }

    @Test fun repeatedRangesAndAHoleDoNotAdvanceThePrefixAndSnapshotCannotMove() {
        val index = ReplayBufferWindow.inspect(clip, 40)
        val reader = ReplayBufferWindow(index)
        reader.returned(10022, 1686)
        reader.returned(0, 10021)
        reader.returned(2500, 7500)
        reader.freeze()
        reader.returned(10021, 1)
        reader.freeze()
        val result = JSONObject().also { reader.write(it) }
        assertEquals(1, result.getInt("httpClientSamples"))
        assertEquals(10021, result.getInt("httpClientPrefixEnd"))
        assertEquals(0, result.getInt("httpClientHighUs"))
    }

    @Test fun joiningExtentsCountsCompleteFramesAndKeepsHighWaterAcrossBFrames() {
        val reader = ReplayBufferWindow(ReplayBufferWindow.inspect(clip, 40))
        reader.returned(10022, 1686)
        reader.returned(0, 10021)
        reader.returned(10021, 1)
        reader.freeze()
        val result = JSONObject().also { reader.write(it) }
        assertEquals(3, result.getInt("httpClientSamples"))
        assertEquals(11708, result.getInt("httpClientLastSampleEnd"))
        assertEquals(200000, result.getInt("httpClientHighUs"))
    }

    @Test fun customAndDescriptorReadsCannotBeCombinedOrAdvanceAfterTheFault() {
        val index=ReplayBufferWindow.inspect(clip,40)
        fun result(descriptorEnd: Int, customEnd: Long): JSONObject {
            val reader=ReplayBufferWindow(index)
            assertEquals(1323, reader.payloadStart())
            if(descriptorEnd>0)reader.returned(0,descriptorEnd)
            reader.freezeNative(customEnd)
            reader.freezeNative(clip.length())
            return JSONObject().also { reader.write(it) }
        }
        assertEquals(2,result(0,10022).getInt("httpClientSamples"))
        assertEquals(1,result(10021,-1).getInt("httpClientSamples"))
        for (end in listOf(-1L,0L,clip.length()+1L,Long.MAX_VALUE)) assertEquals(0,result(0,end).length())
        assertEquals(0,result(10021,10022).length())
    }

    @Test fun media3ReceivesActualPartialRangesFromThePrivateOrigin() {
        val reader = ReplayBufferWindow(ReplayBufferWindow.inspect(clip, 40))
        PlanA25LoopbackOrigin(clip, faultMode = PlanA25LoopbackOrigin.FaultMode.NONE).use { origin ->
            val http = androidx.media3.datasource.DefaultHttpDataSource.Factory().createDataSource()
            http.addTransferListener(reader.listener())
            for ((start, size) in listOf(6939L to 3083L, 1323L to 5616L, 1323L to 5616L)) {
                try {
                    val spec = androidx.media3.datasource.DataSpec.Builder().setUri(origin.url)
                        .setPosition(start).setLength(size).build()
                    assertEquals(size, http.open(spec))
                    val scratch = ByteArray(347)
                    while (http.read(scratch, 0, scratch.size) > 0) { /* drain this range */ }
                } finally { http.close() }
            }
            reader.freeze()
            val stats = JSONObject().also { reader.write(it) }
            assertEquals(2, stats.getInt("httpClientSamples"))
            assertEquals(10022, stats.getInt("httpClientPrefixEnd"))
        }
    }

    @Test fun missingInputOutOfBoundsAndExcessiveFragmentsAreInconclusive() {
        val index = ReplayBufferWindow.inspect(clip, 40)
        for (scenario in 0..3) {
            val reader = ReplayBufferWindow(index)
            when (scenario) {
                0 -> reader.returned(index.start() + 1, 10000)
                1 -> reader.returned(0, index.size().toInt() + 1)
                2 -> { reader.returned(0, 9000); reader.returned(Long.MAX_VALUE, 8) }
                3 -> { reader.returned(0, 9000); repeat(128) { reader.returned(10000 + it*2L, 1) } }
            }
            reader.freeze()
            assertEquals(0, JSONObject().also { reader.write(it) }.length())
        }
    }
}

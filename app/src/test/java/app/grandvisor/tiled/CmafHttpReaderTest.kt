package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Real Media3 DataSource contract tests; no generated F1 media or DRM bypass.
 * The same reader feeds clear archive, CBCS capture, and authorized Cast.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CmafHttpReaderTest {
    private val uri = Uri.parse("https://f1.example/segment.m4s")

    private class BytesSource(
        private val bytes: ByteArray,
        private val reported: Long,
        private val noProgress: Boolean = false,
        private val finalUri: Uri? = Uri.parse("https://f1.example/segment.m4s"),
        private val headers: Map<String,List<String>> = emptyMap(),
    ) : DataSource {
        private var cursor = 0
        override fun open(dataSpec: DataSpec): Long {
            cursor = dataSpec.position.toInt()
            return reported
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (noProgress) return 0
            if (cursor >= bytes.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, 4096, bytes.size - cursor)
            bytes.copyInto(buffer, offset, cursor, cursor + n)
            cursor += n
            return n
        }
        override fun getUri(): Uri? = finalUri
        override fun getResponseHeaders(): Map<String,List<String>> = headers
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun close() = Unit
    }

    private fun reader(bytes: ByteArray, reported: Long, noProgress: Boolean = false) =
        CmafHttpReader(DataSource.Factory { BytesSource(bytes, reported, noProgress) })

    @Test fun preparedPickerDoesNotOpenTheOriginUntilTheForegroundTakesOwnership() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        var opens = 0
        val access = PickerArchiveAccess(DataSource.Factory {
            val source = BytesSource(bytes, bytes.size.toLong())
            object : DataSource by source {
                override fun open(dataSpec: DataSpec): Long {
                    opens++
                    return source.open(dataSpec)
                }
            }
        })
        val reader = CmafHttpReader(access)
        assertThrows(java.io.IOException::class.java) { reader.read(uri, 32) }
        assertEquals(0, opens)
        access.activate()
        assertArrayEquals(bytes, reader.read(uri, 32).bytes)
        assertEquals(1, opens)
    }

    @Test fun reportsActualReadOutcomesWithoutAnEndpointOrInventedProviderTime() {
        val timing = app.grandvisor.A4SwitchTiming(System.nanoTime())
        val bytes = byteArrayOf(4,5,6,7)
        fun read(length: Long) = CmafHttpReader(DataSource.Factory { BytesSource(bytes,length) })
            .read(uri,16,switchRead=timing.Read(app.grandvisor.A4SwitchTiming.Role.VIDEO,449,0))
        assertArrayEquals(bytes,read(4L).bytes)
        assertThrows(java.io.IOException::class.java) { read(6L) }
        val reads = timing.snapshot().getJSONArray("reads")
        assertEquals(2,reads.length())
        assertEquals(4,reads.getJSONObject(0).getInt("bytes"))
        assertEquals(false,reads.getJSONObject(0).has("requestId"))
        assertEquals(false,reads.getJSONObject(1).getBoolean("completed"))
        assertEquals(false,reads.toString().contains("f1.example"))
    }

    @Test fun trackedReadChargesBeforeAllocationAndTransfersWithoutChangingTotal() {
        val accounting=app.grandvisor.MediaMemoryAccounting.process
        val kind=app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        fun total()=accounting.snapshot()[kind]?.owned ?: 0L
        val baseline=total()
        val payload=ByteArray(70000) { 3 }
        var observed=0L
        val source=object:DataSource {
            var offset=0
            override fun open(dataSpec:DataSpec)=C.LENGTH_UNSET.toLong()
            override fun read(buffer:ByteArray,offset:Int,length:Int):Int {
                observed=maxOf(observed,total()-baseline)
                if(this.offset==payload.size)return C.RESULT_END_OF_INPUT
                val count=minOf(length,payload.size-this.offset)
                payload.copyInto(buffer,offset,this.offset,this.offset+count)
                this.offset+=count
                return count
            }
            override fun getUri():Uri=this@CmafHttpReaderTest.uri
            override fun addTransferListener(transferListener:TransferListener)=Unit
            override fun close()=Unit
        }
        val response=CmafHttpReader(DataSource.Factory { source }).read(uri,100000,trackClearMemory=true)
        assertEquals(true,observed>=32768)
        assertEquals(baseline+payload.size,total())
        val owner=Any()
        assertEquals(true,response.transferCharge(owner))
        assertEquals(baseline+payload.size,total())
        response.closeCharge()
        accounting.record(owner,kind,0)
        assertEquals(baseline,total())
    }

    @Test fun overlappingTrackedSourcesTransferIntoOneOwnerAndRetireExactly() {
        val accounting = app.grandvisor.MediaMemoryAccounting.process
        val kind = app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        fun total() = accounting.snapshot()[kind]?.owned ?: 0L
        val baseline = total()
        val first = reader(ByteArray(49_000) { 1 }, 49_000).read(uri, 60_000, trackClearMemory = true)
        val second = reader(ByteArray(73_000) { 2 }, C.LENGTH_UNSET.toLong()).read(uri, 80_000, trackClearMemory = true)
        val owner = Any()
        try {
            assertEquals(baseline + 122_000, total())
            assertEquals(true, second.transferCharge(owner))
            assertEquals(baseline + 122_000, total())
            assertEquals(true, first.transferCharge(owner))
            assertEquals(baseline + 122_000, total())
            first.closeCharge()
            second.closeCharge()
            assertEquals(baseline + 122_000, total())
        } finally {
            first.closeCharge()
            second.closeCharge()
            accounting.record(owner, kind, 0)
        }
        assertEquals(baseline, total())
    }

    @Test fun trackedFailedReadReleasesCapacity() {
        val accounting=app.grandvisor.MediaMemoryAccounting.process
        val kind=app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        val baseline=accounting.snapshot()[kind]?.owned ?: 0L
        assertThrows(PermanentCaptureException::class.java) {
            reader(byteArrayOf(1),100,true).read(uri,100,trackClearMemory=true)
        }
        assertEquals(baseline,accounting.snapshot()[kind]?.owned ?: 0L)
    }

    @Test fun declaredRangeMismatchFailsBeforeReadingOrAllocatingResponse() {
        var reads=0
        var closed=false
        val source=object:DataSource {
            override fun open(dataSpec:DataSpec)=2L
            override fun read(buffer:ByteArray,offset:Int,length:Int):Int{reads++;return C.RESULT_END_OF_INPUT}
            override fun getUri(): Uri? = this@CmafHttpReaderTest.uri
            override fun addTransferListener(transferListener:TransferListener)=Unit
            override fun close(){closed=true}
        }
        assertThrows(PermanentCaptureException::class.java){
            CmafHttpReader(DataSource.Factory{source}).read(uri,16,length=4L)
        }
        assertEquals(0,reads)
        assertEquals(true,closed)
    }

    @Test fun exactKnownLengthReadAvoidsSecondFullByteArrayCopyAndReturnsAllBytes() {
        val original = ByteArray(192 * 1024) { i -> (i * 31).toByte() }
        val response = reader(original, original.size.toLong()).read(uri, original.size)
        assertArrayEquals(original, response.bytes)
        assertEquals(uri, response.uri)
        assertEquals(0L,response.coalescedCopyBytes)
    }

    @Test fun dashDataSpecUsesExactRangeAndRejectsUnderreportedLength() {
        val original = ByteArray(48) { it.toByte() }
        val range = DataSpec.Builder().setUri(uri).setPosition(16).setLength(32).build()
        val result = reader(original, 32L).read(range, 64, verifyEnd = true)
        assertArrayEquals(original.copyOfRange(16, 48), result.bytes)
        assertEquals(0L, result.coalescedCopyBytes)
        val full = DataSpec.Builder().setUri(uri).build()
        assertThrows(PermanentCaptureException::class.java) {
            reader(original, 16L).read(full, 64, verifyEnd = true)
        }
        assertArrayEquals(original, reader(original, C.LENGTH_UNSET.toLong()).read(full, 64, verifyEnd = true).bytes)
    }

    @Test fun unknownLengthStillUsesBoundedFallbackAndReturnsAllBytes() {
        val original = ByteArray(130_099) { i -> (i * 13).toByte() }
        val response = reader(original, C.LENGTH_UNSET.toLong()).read(uri, original.size)
        assertArrayEquals(original, response.bytes)
        assertEquals(original.size.toLong(),response.coalescedCopyBytes)
    }

    private fun boxHeader(size:Int,type:String)=java.nio.ByteBuffer.allocate(8)
        .putInt(size).put(type.toByteArray(Charsets.ISO_8859_1)).array()
    private fun declaredMedia()=boxHeader(8,"moof")+boxHeader(96*1024+8,"mdat")+
        ByteArray(96*1024){(it*31).toByte()}

    @Test fun ordinaryClearFlightSignalsProgressWithoutBorrowingBytesBeforeInspection() {
        val media = declaredMedia()
        for (mode in listOf("exact", "chunked", "redirect", "no-store")) {
            val registry = ArchiveFragmentFlights()
            val key = ArchiveFragmentFlights.Key(FiniteArchiveMetadataReuse.FragmentKey(
                uri.toString(), 0, -1, "init", 0, 5_760_000, 0), "wifi", "onboard", 0)
            val publisher = checkNotNull(registry.publish(key))
            val source = BytesSource(media, if (mode == "chunked") -1L else media.size.toLong(),
                finalUri = if (mode == "redirect") Uri.parse("https://f1.example/other.m4s") else uri,
                headers = if (mode == "no-store") mapOf("Cache-Control" to listOf("no-store")) else emptyMap())
            val limit = media.size.toLong()
            var greatest = 0L
            val tracked = object : DataSource by source {
                // Kotlin delegation otherwise inherits the Java default (empty map).
                override fun getResponseHeaders() = source.responseHeaders
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    greatest = maxOf(greatest, publisher.extension(limit))
                    org.junit.Assert.assertNull(publisher.copyPrefix(limit, 0, null))
                    return source.read(buffer, offset, length)
                }
            }
            val response = CmafHttpReader(DataSource.Factory { tracked }).read(uri, media.size,
                validateClearFraming = true, cacheMetadata = true, clearFlight = publisher)
            assertArrayEquals(media, response.bytes)
            if (mode == "no-store") assertEquals(ArchiveResponseFreshness.Outcome.CACHE_CONTROL_DENIED,
                response.metadataFreshness)
            assertEquals(mode, if (mode == "exact") ArchiveFragmentFlights.MAX_EXTENSION_MS else 0L, greatest)
            val waiting = checkNotNull(registry.join(key, limit))
            publisher.close()
            org.junit.Assert.assertNull(waiting.take(0L))
        }
    }

    private class RecordingProgressive:ProgressiveReadObserver{
        var owner:ByteArray?=null
        var committed=0
        var declined=false
        var nonZeroAtDecline=false
        override fun buffer(bytes:ByteArray){
            org.junit.Assert.assertNull(owner)
            owner=bytes
        }
        override fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long){
            org.junit.Assert.assertSame(owner,bytes)
            assertEquals(committed,offset)
            org.junit.Assert.assertTrue(count>0&&arrivedAt>0)
            committed+=count
        }
        override fun decline(){
            if(!declined)nonZeroAtDecline=owner?.any{it!=0.toByte()}==true
            declined=true
        }
    }

    @Test fun clearHttpContinuesThroughEofWhileProgressiveWorkIsBlocked() = checkAsyncPrefix(truncate = false)

    @Test fun truncatedClearHttpCannotWipeWhilePrefixWorkerBorrowsArray() = checkAsyncPrefix(truncate = true)

    @Test fun saturatedPrefixWorkerKeepsTheSameSequenceAndDrainsAfterTheRead() {
        val pool = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(1))
        val first = CountDownLatch(1)
        val occupied = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val bytes = byteArrayOf(1, 2, 3, 4)
        val listener = object : AsyncClearPrefix {
            var consumed = 0
            override fun buffer(bytes: ByteArray) = Unit
            override fun arrived(offset: Int, count: Int) = Unit
            override fun consume(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
                assertEquals(consumed, offset)
                consumed += count
                if (offset == 0) first.countDown()
            }
            override fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) = Unit
            override fun decline() = throw AssertionError("Published prefix was retired on worker saturation")
        }
        try {
            val input = ProgressiveHttpInput(listener, pool)
            input.declare(bytes, true)
            input.read(bytes, 0, 2, 1L)
            assertTrue(first.await(2, TimeUnit.SECONDS))
            pool.execute { occupied.countDown(); unblock.await(3, TimeUnit.SECONDS) }
            assertTrue(occupied.await(2, TimeUnit.SECONDS))
            pool.execute { }
            input.read(bytes, 2, 1, 2L)
            input.read(bytes, 3, 1, 3L)
            assertEquals(2, listener.consumed)
            assertTrue(input.finish())
            assertEquals(bytes.size, listener.consumed)
        } finally {
            unblock.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(3, TimeUnit.SECONDS))
        }
    }

    private fun checkAsyncPrefix(truncate: Boolean) {
        val expected = declaredMedia()
        val bytes = if (truncate) expected.copyOf(expected.size - 1) else expected
        val processing = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val eof = CountDownLatch(1)
        val source = BytesSource(bytes, expected.size.toLong())
        val paced = object : DataSource by source {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (offset > 0) assertTrue(processing.await(3, TimeUnit.SECONDS))
                return source.read(buffer, offset, length).also { if (it == C.RESULT_END_OF_INPUT) eof.countDown() }
            }
        }
        val listener = object : AsyncClearPrefix {
            var owner: ByteArray? = null
            var processed = 0
            var committed = 0
            var retired = false
            override fun buffer(bytes: ByteArray) { owner = bytes }
            override fun arrived(offset: Int, count: Int) {
                assertEquals(committed, offset)
                committed += count
            }
            override fun consume(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
                assertSame(owner, bytes)
                assertEquals(processed, offset)
                if (offset == 0) {
                    processing.countDown()
                    assertTrue(unblock.await(3, TimeUnit.SECONDS))
                    assertArrayEquals(expected.copyOfRange(0, count), bytes.copyOfRange(0, count))
                }
                processed += count
            }
            override fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
                throw AssertionError("Clear HTTP used the synchronous path")
            }
            override fun decline() {
                assertTrue(requireNotNull(owner).any { it != 0.toByte() })
                retired = true
            }
        }
        val read = FutureTask {
            CmafHttpReader(DataSource.Factory { paced }).read(DataSpec(uri), expected.size,
                verifyEnd = true, validateClearFraming = true, progressive = listener)
        }
        Thread(read).start()
        try {
            assertTrue(eof.await(2, TimeUnit.SECONDS))
            assertEquals(bytes.size, listener.committed)
            assertFalse(read.isDone)
        } finally { unblock.countDown() }
        if (truncate) {
            val failure = assertThrows(ExecutionException::class.java) { read.get(3, TimeUnit.SECONDS) }
            assertTrue(failure.cause is PermanentCaptureException)
            assertTrue(listener.retired)
            assertArrayEquals(ByteArray(expected.size), listener.owner)
        } else {
            val response = read.get(3, TimeUnit.SECONDS)
            assertEquals(expected.size, listener.processed)
            assertSame(listener.owner, response.bytes)
            assertArrayEquals(expected, response.bytes)
            assertFalse(listener.retired)
        }
    }

    @Test fun unknownClearLengthTransfersExactProgressiveOwnerAfterEof(){
        val original=declaredMedia()
        val observer=RecordingProgressive()
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateClearFraming=true,progressive=observer)
        org.junit.Assert.assertSame(observer.owner,response.bytes)
        assertEquals(original.size,observer.committed)
        org.junit.Assert.assertFalse(observer.declined)
        assertArrayEquals(original,response.bytes)
    }

    @Test fun unknownClearTrailingBoxDeclinesBeforeWipingProvisionalOwner(){
        val original=declaredMedia()+boxHeader(8,"free")
        val observer=RecordingProgressive()
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateClearFraming=true,progressive=observer)
        org.junit.Assert.assertTrue(observer.declined&&observer.nonZeroAtDecline)
        org.junit.Assert.assertNotSame(observer.owner,response.bytes)
        assertArrayEquals(ByteArray(requireNotNull(observer.owner).size),observer.owner)
        assertArrayEquals(original,response.bytes)
    }

    @Test fun unknownClearTruncationDeclinesBeforeWipingProvisionalOwner(){
        val original=declaredMedia()
        val observer=RecordingProgressive()
        assertThrows(PermanentCaptureException::class.java){
            reader(original.copyOf(48*1024),C.LENGTH_UNSET.toLong()).read(uri,original.size,
                validateClearFraming=true,progressive=observer)
        }
        org.junit.Assert.assertTrue(observer.declined&&observer.nonZeroAtDecline)
        assertArrayEquals(ByteArray(requireNotNull(observer.owner).size),observer.owner)
    }

    @Test fun unknownClearSizeToEofDeclinesWithoutBorrowingUnboundedOwner(){
        val original=boxHeader(8,"moof")+boxHeader(0,"mdat")+ByteArray(96*1024)
        val observer=RecordingProgressive()
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateClearFraming=true,progressive=observer)
        org.junit.Assert.assertTrue(observer.declined)
        org.junit.Assert.assertNull(observer.owner)
        assertArrayEquals(original,response.bytes)
    }

    @Test fun unknownProtectedLengthStagesExactOwnerBeforeEof(){
        val original=declaredMedia()
        val prefixes=mutableListOf<Int>()
        var owner:ByteArray?=null
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateContainerFraming=true,protectedPrefix={bytes,committed->
                if(owner==null)owner=bytes
                org.junit.Assert.assertSame(owner,bytes)
                prefixes+=committed
            })
        assertArrayEquals(original,response.bytes)
        org.junit.Assert.assertSame(owner,response.bytes)
        org.junit.Assert.assertTrue(prefixes.any{it<original.size})
        assertEquals(original.size,prefixes.last())
        org.junit.Assert.assertTrue(response.coalescedCopyBytes in 1L until original.size.toLong())
    }

    @Test fun unknownProtectedLengthOffersSmallPrefixBeforeTheNextNetworkRead() {
        val payload = ByteArray(8_192) { 5 }
        val original = boxHeader(8, "moof") + boxHeader(8 + payload.size, "mdat") + payload
        var firstPrefix: Int? = null
        var nextRead = false
        val httpReader = CmafHttpReader(DataSource.Factory {
            val source = BytesSource(original, C.LENGTH_UNSET.toLong())
            object : DataSource by source {
                private var calls = 0
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (++calls == 2) {
                        assertEquals(4_096, firstPrefix)
                        nextRead = true
                    }
                    return source.read(buffer, offset, length)
                }
            }
        })
        val response = httpReader.read(uri, original.size, validateContainerFraming = true,
            protectedPrefix = { _, committed -> if (firstPrefix == null) firstPrefix = committed })
        assertTrue(nextRead)
        assertArrayEquals(original, response.bytes)
    }

    @Test fun completeProtectedBodyIsAvailableToThePlannerBeforeTheEofProbe() {
        val media = declaredMedia()
        var completePrefix: ByteArray? = null
        var probed = false
        val httpReader = CmafHttpReader(DataSource.Factory {
            val source = BytesSource(media, media.size.toLong())
            object : DataSource by source {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (offset == 0 && length == 1) {
                        assertArrayEquals(media, completePrefix)
                        probed = true
                    }
                    return source.read(buffer, offset, length)
                }
            }
        })
        val response = httpReader.read(DataSpec.Builder().setUri(uri).build(), media.size, verifyEnd = true,
            validateContainerFraming = true, protectedPrefix = { bytes, committed ->
                if (committed == bytes.size) completePrefix = bytes
            })
        assertTrue(probed)
        assertSame(completePrefix, response.bytes)
    }

    @Test fun originFramingEvidenceRequiresBytesInALaterRead() {
        fun read(payloadSize: Int, trailing: ByteArray): CmafHttpReader.Response {
            val media = boxHeader(8, "moof") + boxHeader(8 + payloadSize, "mdat") + ByteArray(payloadSize) + trailing
            return reader(media, media.size.toLong()).read(DataSpec.Builder().setUri(uri).build(), media.size,
                verifyEnd = true, validateContainerFraming = true)
        }
        assertEquals(4_096, read(4_080, boxHeader(8, "free")).firstUnitBytesBeforeTail)
        assertEquals(null, read(16, boxHeader(8, "free")).firstUnitBytesBeforeTail)
        assertEquals(null, read(4_080, byteArrayOf()).firstUnitBytesBeforeTail)
    }

    @Test fun protectedCandidateOwnsOnlyTheFirstUnitWhenTheReadAlsoContainsTailBytes() {
        val first = boxHeader(8, "moof") + boxHeader(24, "mdat") + ByteArray(16) { 7 }
        val complete = first + boxHeader(8, "free")
        for (reported in listOf(complete.size.toLong(), C.LENGTH_UNSET.toLong())) {
            var detached: ByteArray? = null
            var callbacks = 0
            val response = reader(complete, reported).read(DataSpec(uri), complete.size,
                verifyEnd = true, validateContainerFraming = true, onFramedProtectedUnit = {
                    callbacks++
                    detached = it.takeBytes()
                    assertThrows(IllegalStateException::class.java) { it.takeBytes() }
                })
            assertEquals(1, callbacks)
            assertArrayEquals(first, detached)
            assertArrayEquals(complete, response.bytes)
            requireNotNull(detached).fill(0)
            assertArrayEquals(complete, response.bytes)
        }
    }

    @Test fun protectedCandidateRequiresExactAuthorizedHttpRangeForEarlyPublication() {
        val first = boxHeader(8, "moof") + boxHeader(24, "mdat") + ByteArray(16)
        fun evidence(status: Int, headers: Map<String, List<String>>, length: Long = first.size.toLong(),
                     finalUri: Uri = uri): Boolean? {
            val bytes = first + boxHeader(8, "free")
            val source = BytesSource(bytes, length, finalUri = finalUri, headers = headers)
            val wrapped = object : DataSource by source, app.grandvisor.PlanRHttpStatus {
                override fun getResponseHeaders() = source.responseHeaders
                override fun planRResponseCode() = status
            }
            var result: Boolean? = null
            try {
                CmafHttpReader(DataSource.Factory { wrapped }).read(
                    DataSpec.Builder().setUri(uri).setLength(length).build(), bytes.size,
                    verifyEnd = true, validateContainerFraming = true,
                    onFramedProtectedUnit = { result = it.exactBoundedRange })
            } catch (_: PermanentCaptureException) {
                // The mock can expose a tail beyond its declared range; the
                // original EOF verification must still reject it.
            }
            return result
        }
        val matching = mapOf("Content-Range" to listOf("bytes 0-${first.size - 1}/${first.size + 8}"))
        assertEquals(true, evidence(206, matching))
        assertEquals(false, evidence(200, matching))
        assertEquals(false, evidence(206, mapOf("Content-Range" to listOf("bytes 1-${first.size}/${first.size + 8}"))))
        assertEquals(false, evidence(206, mapOf("Content-Range" to listOf("bytes 0-${first.size - 1}/${first.size - 1}"))))
        assertEquals(false, evidence(206, matching + ("Content-Encoding" to listOf("gzip"))))
        assertEquals(false, evidence(206, mapOf("Content-Range" to listOf("bytes 0-${first.size - 1}/${first.size + 8}", "bytes 0-${first.size - 1}/${first.size + 8}"))))
        assertEquals(null, evidence(206, matching, finalUri = Uri.parse("https://f1.example/other.m4s")))
        // One complete framed prefix cannot qualify if the indexed range also
        // includes trailing bytes, even when the range headers match.
        val all = first.size + 8L
        assertEquals(false, evidence(206, mapOf("Content-Range" to listOf("bytes 0-${all - 1}/$all")), all))
    }

    @Test fun redirectedProtectedResponseDoesNotOfferACandidate() {
        val first = boxHeader(8, "moof") + boxHeader(24, "mdat") + ByteArray(16)
        val redirected = Uri.parse("https://f1.example/other.m4s")
        val capture = CmafHttpReader(DataSource.Factory { BytesSource(first, first.size.toLong(), finalUri = redirected) })
        val response = capture.read(DataSpec(uri), first.size, verifyEnd = true,
            validateContainerFraming = true, onFramedProtectedUnit = { error("Redirected response offered an early unit") })
        assertEquals(redirected, response.uri)
        assertArrayEquals(first, response.bytes)
    }

    @Test fun trailingBoxRejectsProvisionalIdentityWithoutLosingBytes(){
        val original=declaredMedia()+boxHeader(8,"free")
        var owner:ByteArray?=null
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateContainerFraming=true,protectedPrefix={bytes,_->owner=bytes})
        assertArrayEquals(original,response.bytes)
        org.junit.Assert.assertNotNull(owner)
        org.junit.Assert.assertNotSame(owner,response.bytes)
        // Opaque protected callback has no decline acknowledgement. The
        // original backing remains immutable until its borrower releases it.
        assertArrayEquals(declaredMedia(),owner)
        retireRetained(requireNotNull(owner),app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE)
    }

    @Test fun truncatedDeclaredExtentKeepsUnconfirmedProtectedBorrow(){
        val original=declaredMedia()
        var owner:ByteArray?=null
        assertThrows(PermanentCaptureException::class.java){
            reader(original.copyOf(48*1024),C.LENGTH_UNSET.toLong()).read(uri,original.size,
                validateContainerFraming=true,protectedPrefix={bytes,_->owner=bytes})
        }
        org.junit.Assert.assertNotNull(owner)
        assertArrayEquals(original.copyOf(48*1024),requireNotNull(owner).copyOf(48*1024))
        retireRetained(requireNotNull(owner),app.grandvisor.MediaMemoryAccounting.Kind.PROTECTED_SOURCE)
    }

    private fun retireRetained(bytes:ByteArray,kind:app.grandvisor.MediaMemoryAccounting.Kind){
        bytes.fill(0)
        app.grandvisor.MediaMemoryAccounting.process.record(bytes,kind,0)
    }

    @Test fun callbackThrowableDeclinesAndWipesBothDeclaredAndProvisionalOwners(){
        val original=declaredMedia()
        val accounting=app.grandvisor.MediaMemoryAccounting.process
        val kind=app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        for(reported in listOf(original.size.toLong(),C.LENGTH_UNSET.toLong())){
            val baseline=accounting.snapshot()[kind]?.owned?:0L
            var owner:ByteArray?=null
            var declined=0
            val failure=AssertionError("fixture read callback")
            val observer=object:ProgressiveReadObserver{
                override fun buffer(bytes:ByteArray){owner=bytes}
                override fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long){throw failure}
                override fun decline(){
                    declined++
                    org.junit.Assert.assertTrue(requireNotNull(owner).any{it!=0.toByte()})
                }
            }
            val actual=assertThrows(AssertionError::class.java){
                reader(original,reported).read(uri,original.size,validateClearFraming=true,
                    progressive=observer,trackClearMemory=true)
            }
            org.junit.Assert.assertSame(failure,actual)
            assertEquals(1,declined)
            assertArrayEquals(ByteArray(requireNotNull(owner).size),owner)
            assertEquals(baseline,accounting.snapshot()[kind]?.owned?:0L)
        }
    }

    @Test fun failedDeclinePreservesPrimaryThrowableAndChargesOnlyUnconfirmedBorrow(){
        val original=declaredMedia()
        val accounting=app.grandvisor.MediaMemoryAccounting.process
        val kind=app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        for(reported in listOf(original.size.toLong(),C.LENGTH_UNSET.toLong())){
            val baseline=accounting.snapshot()[kind]?.owned?:0L
            var owner:ByteArray?=null
            var declined=0
            val failure=AssertionError("fixture read callback")
            val declineFailure=LinkageError("unconfirmed borrow")
            val observer=object:ProgressiveReadObserver{
                override fun buffer(bytes:ByteArray){owner=bytes}
                override fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long){throw failure}
                override fun decline(){declined++;throw declineFailure}
            }
            val actual=assertThrows(AssertionError::class.java){
                reader(original,reported).read(uri,original.size,validateClearFraming=true,
                    progressive=observer,trackClearMemory=true)
            }
            org.junit.Assert.assertSame(failure,actual)
            org.junit.Assert.assertSame(declineFailure,actual.suppressed.single())
            assertEquals(1,declined)
            val retained=requireNotNull(owner)
            try{
                org.junit.Assert.assertTrue(retained.any{it!=0.toByte()})
                assertEquals(baseline+retained.size,accounting.snapshot()[kind]?.owned?:0L)
            }finally{retireRetained(retained,kind)}
            assertEquals(baseline,accounting.snapshot()[kind]?.owned?:0L)
        }
    }

    @Test fun sizeToEofRemainsOnCompletePath(){
        val original=boxHeader(8,"moof")+boxHeader(0,"mdat")+ByteArray(96*1024)
        var calls=0
        val response=reader(original,C.LENGTH_UNSET.toLong()).read(uri,original.size,
            validateContainerFraming=true,protectedPrefix={_,_->calls++})
        assertEquals(0,calls)
        assertArrayEquals(original,response.bytes)
    }

    @Test fun bothKnownLengthAndUnknownLengthRejectTruncationAndZeroProgress() {
        val content = byteArrayOf(1, 2, 3, 4, 5)
        assertThrows(PermanentCaptureException::class.java) {
            reader(content, 12L).read(uri, 20)
        }
        assertThrows(PermanentCaptureException::class.java) {
            reader(content, C.LENGTH_UNSET.toLong(), noProgress = true).read(uri, 20)
        }
        assertThrows(PermanentCaptureException::class.java) {
            reader(content, 5L, noProgress = true).read(uri, 20)
        }
        assertThrows(PermanentCaptureException::class.java) {
            reader(content, content.size.toLong()).read(uri, 4)
        }
    }

    @Test fun singleExactUnknownLengthChunkTransfersOwnershipWithoutCoalescing() {
        val exact = ByteArray(32 * 1024) { (it * 13).toByte() }
        val result = reader(exact, C.LENGTH_UNSET.toLong()).read(uri, exact.size)
        assertArrayEquals(exact, result.bytes)
        assertEquals(0L, result.coalescedCopyBytes)
    }

    @Test fun unknownLengthAcceptsExactChunkBoundaryAndRejectsOneExtraByte() {
        val exact = ByteArray(64 * 1024) { it.toByte() }
        assertArrayEquals(exact, reader(exact, C.LENGTH_UNSET.toLong()).read(uri, exact.size).bytes)
        assertThrows(PermanentCaptureException::class.java) {
            reader(exact, C.LENGTH_UNSET.toLong()).read(uri, exact.size - 1)
        }
    }

    @Test fun unknownLengthAllowsEmptyDataButRejectsOversizedUntrustedContent() {
        assertEquals(0, reader(byteArrayOf(), C.LENGTH_UNSET.toLong()).read(uri, 1).bytes.size)
        val tooLarge = ByteArray(96 * 1024) { (it * 3).toByte() }
        assertThrows(PermanentCaptureException::class.java) {
            reader(tooLarge, C.LENGTH_UNSET.toLong()).read(uri, 48 * 1024)
        }
    }

    @Test fun knownLengthIofailureWipesPartialCiphertextAndClosesSource() {
        var capturedBuffer: ByteArray? = null
        var closed = false
        var calls = 0
        val source = object : DataSource {
            override fun open(dataSpec: DataSpec) = 16L
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                capturedBuffer = buffer
                calls++
                if (calls == 2) throw java.io.IOException("network interrupted")
                repeat(8) { buffer[offset + it] = 0x55.toByte() }
                return 8
            }
            override fun getUri(): Uri? = uri
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun close() { closed = true }
        }
        assertThrows(java.io.IOException::class.java) {
            CmafHttpReader(DataSource.Factory { source }).read(uri, 16)
        }
        assertEquals(true, closed)
        assertArrayEquals(ByteArray(16), capturedBuffer)
    }

    @Test fun unknownLengthIofailureWipesAllTransientChunksAndClosesSource() {
        val borrowed = mutableListOf<ByteArray>()
        var closed = false
        var calls = 0
        val source = object : DataSource {
            override fun open(dataSpec: DataSpec) = C.LENGTH_UNSET.toLong()
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                borrowed.add(buffer)
                calls++
                if (calls == 2) throw java.io.IOException("connection reset")
                repeat(length) { buffer[offset + it] = 0x41.toByte() }
                return length
            }
            override fun getUri(): Uri? = uri
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun close() { closed = true }
        }
        assertThrows(java.io.IOException::class.java) {
            CmafHttpReader(DataSource.Factory { source }).read(uri, 64 * 1024)
        }
        assertEquals(true, closed)
        assertEquals(2, borrowed.size)
        borrowed.forEach { assertArrayEquals(ByteArray(it.size), it) }
    }

    @Test fun explicitRangeWithUnknownOpenLengthAvoidsFullCoalescingAndChecksEof() {
        val original = ByteArray(130_099) { (it * 13).toByte() }
        val result = reader(original, C.LENGTH_UNSET.toLong()).read(uri, original.size,
            offset = 16, length = original.size.toLong() - 16)
        assertArrayEquals(original.copyOfRange(16, original.size), result.bytes)
        assertEquals(0L, result.coalescedCopyBytes)
        assertThrows(PermanentCaptureException::class.java) {
            reader(original, C.LENGTH_UNSET.toLong()).read(uri, original.size + 1,
                length = original.size.toLong() + 1)
        }
        assertThrows(PermanentCaptureException::class.java) {
            reader(original, C.LENGTH_UNSET.toLong()).read(uri, original.size,
                length = original.size.toLong() - 1)
        }
    }

    @Test fun explicitRangeMustMatchReturnedBytesInBothTransferModes() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        assertThrows(PermanentCaptureException::class.java) {
            reader(bytes, bytes.size.toLong()).read(uri, 20, length = 3)
        }
        assertThrows(PermanentCaptureException::class.java) {
            reader(bytes, C.LENGTH_UNSET.toLong()).read(uri, 20, length = 3)
        }
    }

    @Test fun cacheFreshnessRequiresObservedExactResponseUri() {
        fun response(finalUri: Uri?) = CmafHttpReader(DataSource.Factory {
            BytesSource(byteArrayOf(1,2,3), 3L, finalUri=finalUri,
                headers=mapOf("Cache-Control" to listOf("max-age=30")))
        }).read(uri, 16, cacheMetadata=true)
        val exact = response(uri)
        org.junit.Assert.assertTrue(exact.metadataTtlMs > 0)
        org.junit.Assert.assertTrue(exact.metadataExpiresAtMs > 0)
        assertEquals(ArchiveResponseFreshness.Outcome.FRESH, exact.metadataFreshness)
        for (unverified in listOf(response(Uri.parse("https://f1.example/redirected.m4s")), response(null))) {
            assertEquals(0L, unverified.metadataTtlMs)
            assertEquals(0L, unverified.metadataExpiresAtMs)
            assertEquals(ArchiveResponseFreshness.Outcome.URI_MISMATCH, unverified.metadataFreshness)
        }
    }

    @Test fun provenNativeVaryTurnsAnExactSecondArchiveReadIntoScopedReuse() {
        val first = byteArrayOf(1, 2, 3, 4)
        val key = FiniteArchiveMetadataReuse.FragmentKey(
            uri.toString(), 0, C.LENGTH_UNSET.toLong(), "fixture-init", 0, 5_760_000, 0)
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true)
        val scope = cache.scope("fixture-ua", "fixture-token", "fixture-entitlement")
        val network = "fixture-network"
        var opens = 0
        val transport = DataSource.Factory {
            val source = BytesSource(first, first.size.toLong(), headers = mapOf(
                "Vary" to listOf("Origin, Access-Control-Request-Headers, Accept-Encoding"),
                "Cache-Control" to listOf("max-age=60")))
            object : DataSource by source, ArchiveRequestVariantEvidence {
                override fun open(dataSpec: DataSpec): Long {
                    opens++
                    return source.open(dataSpec)
                }

                override fun getResponseHeaders() = source.responseHeaders

                override fun boundArchiveVariants() =
                    ArchiveResponseFreshness.attestNativeSelectors({ emptyList() }, expectedRange = null)
            }
        }
        val access = PickerArchiveAccess(transport)
        access.activate()
        fun load(): ByteArray {
            scope.fragmentHit(key, 64, network, requireNetworkScope = true)?.let { return it.bytes }
            val response = CmafHttpReader(access).read(uri, 64, cacheMetadata = true)
            assertEquals(ArchiveResponseFreshness.Outcome.FRESH, response.metadataFreshness)
            org.junit.Assert.assertTrue(scope.rememberReplayFragment(key, response.bytes, response.metadataTtlMs,
                64, scope.fragmentTicket()!!, network, false, expiresAtMs = response.metadataExpiresAtMs))
            return response.bytes
        }
        assertArrayEquals(first, load())
        assertArrayEquals(first, load())
        assertEquals(1, opens)
        org.junit.Assert.assertNull(scope.fragmentHit(key, 64, "other-network", requireNetworkScope = true))
        org.junit.Assert.assertNull(scope.fragmentHit(key.copy(initDigest = "other-rendition"),
            64, network, requireNetworkScope = true))
        cache.scope("fixture-ua", "other-token", "fixture-entitlement")
        org.junit.Assert.assertNull(scope.fragmentHit(key, 64, network, requireNetworkScope = true))
    }

}

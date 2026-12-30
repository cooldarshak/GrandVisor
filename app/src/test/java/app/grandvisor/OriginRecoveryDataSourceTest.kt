package app.grandvisor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.io.FileNotFoundException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36])
class OriginRecoveryDataSourceTest {
    @Test fun composedRetryUsesActualUpstreamOriginNotSyntheticManifestOrCredentials() {
        val data=DataSpec.Builder().setUri(Uri.parse("https://media.example:8443/segment.m4s?secret=test")).build()
        val upstream=androidx.media3.datasource.HttpDataSource.HttpDataSourceException.createForIOException(
            SocketTimeoutException(),data,androidx.media3.datasource.HttpDataSource.HttpDataSourceException.TYPE_READ)
        val wrapper=java.io.IOException("composed",upstream)
        assertEquals("https://media.example:8443",NetworkRetryBudget.upstreamOrigin(wrapper))
        val admission=OriginAdmissionException(OriginAdmissionReason.DEADLINE,"no wire","https://media.example:8443")
        assertEquals("https://media.example:8443",NetworkRetryBudget.upstreamOrigin(admission))
        assertNull(NetworkRetryBudget.upstreamOrigin(SocketTimeoutException()))
        assertNull(NetworkRetryBudget.originOf(Uri.parse("archive://fixture/local.mpd")))
    }

    private val uri = Uri.parse("https://fixture/media.m4s")
    private val spec = DataSpec.Builder().setUri(uri).setPosition(3).setLength(2).build()
    private val sequence = AtomicLong()
    private val key = "https://fixture:443"
    private fun observe() = OriginRecoveryGate.Observation(sequence.incrementAndGet(), 1L)
    private class Source(private val uri: Uri, private val failure: Exception? = null,
                         var onRead: Exception? = null) : DataSource {
        var opened: DataSpec? = null
        var reads = 0
        var closes = 0
        override fun open(dataSpec: DataSpec): Long {
            opened = dataSpec
            failure?.let { throw it }
            return 2L
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            onRead?.let { throw it }
            if (reads++ != 0) return C.RESULT_END_OF_INPUT
            buffer[offset] = 17
            buffer[offset + 1] = 18
            return 2
        }
        override fun getUri(): Uri = uri
        override fun addTransferListener(transferListener: TransferListener) = Unit
        var closeFailure: Exception? = null
        override fun close() { closes++; closeFailure?.let { throw it } }
    }
    private fun wrap(source: Source, gate: OriginRecoveryGate, speculative: Boolean = false) =
        OriginRecoveryDataSource(source, gate, ::observe, speculative)

    @Test fun directorWakesOnlyOnLastConfirmedProgrammeRelease() = runBlocking {
        val gate = OriginRecoveryGate()
        val transport = Source(uri)
        val first = OriginRecoveryDataSource(Source(uri),gate,::observe,nativeAdmission=true)
        val second = OriginRecoveryDataSource(transport,gate,::observe,nativeAdmission=true)
        val extra = OriginRecoveryDataSource(Source(uri),gate,::observe,
            priority=OriginRecoveryPriority.PREPARATION,nativeAdmission=true)
        withTimeout(2_000L) {
            MediaOriginRecovery.awaitProgrammeIdle()
            try {
                first.open(spec)
                second.open(spec)
                extra.open(spec)
                var wakes = 0
                val pending = launch(start=CoroutineStart.UNDISPATCHED) {
                    MediaOriginRecovery.awaitProgrammeIdle()
                    wakes++
                }
                extra.close()
                first.close()
                first.close()
                yield()
                assertEquals(0,wakes)
                transport.closeFailure = java.io.IOException("close not confirmed")
                assertThrows(java.io.IOException::class.java) { second.close() }
                yield()
                assertEquals(0,wakes)
                transport.closeFailure = null
                second.close()
                pending.join()
                second.close()
                assertEquals(1,wakes)
                assertEquals(0,MediaOriginRecovery.programmeReads.get())
                MediaOriginRecovery.awaitProgrammeIdle()
            } finally {
                transport.closeFailure = null
                first.close()
                second.close()
                extra.close()
            }
        }
    }

    @Test fun cancelledWaiterAndImmediateRefillCannotWakeStaleDemand() = runBlocking {
        val gate = OriginRecoveryGate()
        val programme = OriginRecoveryDataSource(Source(uri),gate,::observe,nativeAdmission=true)
        withTimeout(2_000L) {
            try {
                programme.open(spec)
                val stale = launch(start=CoroutineStart.UNDISPATCHED) {
                    MediaOriginRecovery.awaitProgrammeIdle()
                    fail("revoked demand resumed")
                }
                val pending = launch(start=CoroutineStart.UNDISPATCHED) {
                    MediaOriginRecovery.awaitProgrammeIdle()
                }
                stale.cancelAndJoin()
                programme.close()
                programme.open(spec) // another refill before the waiting looper runs
                yield()
                assertTrue(pending.isActive)
                programme.close()
                pending.join()
                assertTrue(stale.isCancelled)
                assertTrue(pending.isCompleted)
            } finally {
                programme.close()
            }
        }
    }

    @Test fun forwardsOpenedHeadersThroughBothArchiveWrappers() {
        val headers = mapOf("Cache-Control" to listOf("max-age=120"), "Accept-Ranges" to listOf("bytes"))
        val transport = object : DataSource by Source(uri) {
            override fun getResponseHeaders() = headers
        }
        val recovery = OriginRecoveryDataSource(transport, OriginRecoveryGate(), ::observe)
        val access = app.grandvisor.tiled.PickerArchiveAccess(DataSource.Factory { recovery })
        access.activate()
        val active = access.createDataSource()
        active.open(spec)
        try {
            assertEquals(headers, recovery.responseHeaders)
            assertEquals(headers, active.responseHeaders)
        } finally {
            active.close()
        }
    }

    @Test fun cameraOpenRetriesTheSameRangeAfterClosingTheTimedOutRequest() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        val attempted = mutableListOf<DataSpec>()
        var closed = 0
        val upstream = object : DataSource by Source(uri) {
            override fun open(dataSpec: DataSpec): Long {
                attempted += dataSpec
                assertEquals(attempted.size - 1, closed)
                if (attempted.size == 1) throw SocketTimeoutException("no headers")
                return 2L
            }

            override fun close() { closed++ }
        }
        val candidate = OriginRecoveryDataSource(upstream, gate, ::observe,
            priority = OriginRecoveryPriority.PREPARATION)
        assertEquals(2L, candidate.open(spec))
        assertEquals(listOf(spec, spec), attempted)
        assertEquals(2, candidate.read(ByteArray(2), 0, 2))
        candidate.close()
        assertEquals(2, closed)
    }

    @Test fun cameraOpenDoesNotRetryWhenTheSocketCouldNotBeClosed() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        val upstream = Source(uri, SocketTimeoutException("no headers"))
        upstream.closeFailure = java.io.IOException("close failed")
        val candidate = OriginRecoveryDataSource(upstream, gate, ::observe,
            priority = OriginRecoveryPriority.PREPARATION)
        assertThrows(SocketTimeoutException::class.java) { candidate.open(spec) }
        assertEquals(1, upstream.closes)
        upstream.closeFailure = null
        candidate.close()
        assertEquals(2, upstream.closes)
    }

    @Test fun reusedDataSourceAdoptsPromotionAtTheNextOpen() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        var role = OriginRecoveryPriority.PREPARATION
        var opens = 0
        val upstream = object : DataSource by Source(uri) {
            override fun open(dataSpec: DataSpec): Long {
                opens++
                if (opens != 2) {
                    role = OriginRecoveryPriority.PROGRAMME
                    throw SocketTimeoutException("no headers")
                }
                return 2L
            }
        }
        val source = OriginRecoveryDataSource(upstream, gate, ::observe, priorityOnOpen = { role })
        assertEquals(2L, source.open(spec))
        assertEquals(2, source.read(ByteArray(2), 0, 2))
        source.close()
        assertThrows(SocketTimeoutException::class.java) { source.open(spec) }
        assertEquals(3, opens)
        source.close()
    }

    @Test fun programmeReadsWhileRecoveryProbeForNewCameraWaitsForHeaders() {
        val gate = OriginRecoveryGate(waitMs = 1_000L, cooldownMs = 0L)
        val failed = wrap(Source(uri, SocketTimeoutException("origin stalled")), gate)
        assertThrows(SocketTimeoutException::class.java) { failed.open(spec) }
        val cameraRequested = CountDownLatch(1)
        val cameraReady = CountDownLatch(1)
        val upstream = object : DataSource by Source(uri) {
            override fun open(dataSpec: DataSpec): Long {
                cameraRequested.countDown()
                check(cameraReady.await(4, TimeUnit.SECONDS))
                return 2L
            }
        }
        val camera = OriginRecoveryDataSource(upstream, gate, ::observe,
            priority = OriginRecoveryPriority.PREPARATION)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<Long> { try { camera.open(spec) } finally { camera.close() } }
            assertTrue(cameraRequested.await(2, TimeUnit.SECONDS))
            val segment853 = spec.buildUpon().setUri(Uri.parse("https://fixture/archive/853.m4s")).build()
            val playing = wrap(Source(segment853.uri), gate)
            assertEquals(2L, playing.open(segment853))
            val bytes = ByteArray(2)
            assertEquals(2, playing.read(bytes, 0, 2))
            assertArrayEquals(byteArrayOf(17, 18), bytes)
            playing.close()
            assertFalse(pending.isDone)
            cameraReady.countDown()
            assertEquals(2L, pending.get(2, TimeUnit.SECONDS).toLong())
        } finally {
            cameraReady.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun actualOpenCarriesMandatoryOrSpeculativeRoleOnlyForItsCall() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val observed = mutableListOf<PlanVRequestRole>()
        fun wrapped(speculative: Boolean): OriginRecoveryDataSource {
            val upstream = object : DataSource {
                override fun open(dataSpec: DataSpec): Long { observed += MediaRequestRole.current(); return 0L }
                override fun read(buffer: ByteArray, offset: Int, length: Int) = C.RESULT_END_OF_INPUT
                override fun getUri(): Uri = uri
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun close() = Unit
            }
            return OriginRecoveryDataSource(upstream, gate, ::observe, speculative)
        }
        for (speculative in listOf(false, true)) {
            val source = wrapped(speculative)
            source.open(spec)
            source.close()
            assertEquals(PlanVRequestRole.UNCLASSIFIED, MediaRequestRole.current())
        }
        assertEquals(listOf(PlanVRequestRole.MANDATORY, PlanVRequestRole.SPECULATIVE), observed)
    }

    @Test fun archiveSegment853InterruptedBodyIsRetryableAndDoesNotOpenASpeculativeRequest() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val request = spec.buildUpon().setUri(Uri.parse("https://fixture/archive/853.m4s")).build()
        val truncated = object : DataSource {
            private var delivered = false
            override fun open(dataSpec: DataSpec): Long = 2L
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (delivered) return C.RESULT_END_OF_INPUT
                delivered = true
                buffer[offset] = 17
                return 1
            }
            override fun getUri(): Uri = request.uri
            override fun addTransferListener(transferListener: TransferListener) = Unit
            override fun close() = Unit
        }
        val first = OriginRecoveryDataSource(truncated, gate, ::observe)
        first.open(request)
        val bytes = ByteArray(2)
        assertEquals(1, first.read(bytes, 0, 2))
        val failure = assertThrows(OriginTruncatedBodyException::class.java) { first.read(bytes, 1, 1) }
        assertEquals(NetworkRetryBudget.Failure.TRUNCATED_BODY, NetworkRetryBudget.classify(failure))
        assertTrue(NetworkRetryBudget.isTransient(failure))
        assertEquals(key, NetworkRetryBudget.upstreamOrigin(failure))
        val unused = Source(uri)
        assertThrows(ConnectException::class.java) { wrap(unused, gate, true).open(request) }
        assertNull(unused.opened)
        val recovery = wrap(Source(uri), gate)
        recovery.open(request)
        assertEquals(2, recovery.read(bytes, 0, 2))
        assertEquals(C.RESULT_END_OF_INPUT, recovery.read(bytes, 0, 2))
        recovery.close()
    }

    @Test fun providerThrowingUnexpectedEndOfDeclaredBodyIsRetryable() {
        val prematureEnd = java.net.ProtocolException("unexpected end of stream")
        val upstream = Source(uri, onRead = androidx.media3.datasource.HttpDataSource.HttpDataSourceException
            .createForIOException(prematureEnd, spec, androidx.media3.datasource.HttpDataSource.HttpDataSourceException.TYPE_READ))
        val source = wrap(upstream, OriginRecoveryGate(cooldownMs = 0L))
        source.open(spec)
        val error = assertThrows(OriginTruncatedBodyException::class.java) { source.read(ByteArray(2), 0, 2) }
        assertSame(prematureEnd, error.cause?.cause)
        assertTrue(NetworkRetryBudget.isTransient(error))
        assertEquals(1, upstream.closes)
    }

    @Test fun terminalProviderFailureIsObservedEvenWhenCloseDoesNotThrow() {
        for (reason in listOf(NetworkRetryBudget.Failure.SOCKET_TIMEOUT,NetworkRetryBudget.Failure.CANCELLED)) {
            val gate = OriginRecoveryGate(cooldownMs = 0)
            val body = Source(uri)
            val upstream = object : DataSource by body, PlanRHttpStatus {
                override fun planRResponseCode() = 200
                override fun planRProviderFailure() = reason.takeIf { body.closes > 0 }
            }
            val source = OriginRecoveryDataSource(upstream,gate,::observe)
            source.open(spec)
            source.close()
            source.close()
            assertEquals(1,body.closes)
            val next = gate.acquire(key,::observe)
            assertEquals(reason == NetworkRetryBudget.Failure.SOCKET_TIMEOUT,next.probe)
            gate.complete(next,OriginRecoveryGate.Outcome.REACHABLE,observe())
        }
    }

    @Test fun transportFailureEntersOutageAndProbeUsesOriginalSpecAndBytes() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val timeout = SocketTimeoutException("fixture")
        val failure = Source(uri, onRead = timeout)
        val first = wrap(failure, gate)
        first.open(spec)
        assertSame(timeout, assertThrows(SocketTimeoutException::class.java) { first.read(ByteArray(2), 0, 2) })
        first.close()
        val warm = Source(uri)
        val deferred = wrap(warm, gate, true)
        assertThrows(ConnectException::class.java) { deferred.open(spec) }
        deferred.close()
        assertNull(warm.opened)
        val upstream = Source(uri)
        val probe = wrap(upstream, gate)
        assertEquals(2L, probe.open(spec))
        assertSame(spec, upstream.opened)
        val bytes = ByteArray(2)
        assertEquals(2, probe.read(bytes, 0, 2))
        assertArrayEquals(byteArrayOf(17,18), bytes)
        probe.close()
        assertEquals(1, upstream.closes)
        assertFalse(gate.acquire(key, ::observe).probe)
    }

    @Test fun bytesReturnedWhileEditIsCancelledDoNotFinishTheRecoveryProbe() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        gate.complete(gate.acquire(key, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val transport = Source(uri)
        var cancelled = false
        val upstream = object : DataSource by transport {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = transport.read(buffer, offset, length)
                cancelled = true
                return count
            }
        }
        val probe = OriginRecoveryDataSource(upstream, gate, ::observe, playbackReadCancelled = { cancelled })
        assertEquals(2L, probe.open(spec))
        val failure = assertThrows(InterruptedIOException::class.java) { probe.read(ByteArray(2), 0, 2) }
        assertEquals(NetworkRetryBudget.Failure.CANCELLED, NetworkRetryBudget.classify(failure))
        probe.close()
        assertEquals(1, transport.reads)
        assertEquals(1, transport.closes)
        assertTrue(gate.acquire(key, ::observe).probe)
    }

    @Test fun fatalAndCancelledOpenDoNotManufactureTransportOutages() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        for (failure in listOf(FileNotFoundException("fixture"), InterruptedIOException("fixture"))) {
            val source = Source(uri, failure)
            val wrapped = wrap(source, gate)
            assertSame(failure, assertThrows(java.io.IOException::class.java) { wrapped.open(spec) })
            wrapped.close()
            assertFalse(gate.acquire(key, ::observe).probe)
        }
    }

    @Test fun supersededArchiveReadDoesNotElectARecoveryProbeForProgramme() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val error = SocketTimeoutException("fixture body timeout")
        var cancelled = false
        val transport = Source(uri, onRead = error)
        val upstream = object : DataSource by transport {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                cancelled = true
                return transport.read(buffer, offset, length)
            }
        }
        val source = OriginRecoveryDataSource(upstream, gate, ::observe, playbackReadCancelled = { cancelled })
        assertEquals(2L, source.open(spec))
        val retired = assertThrows(InterruptedIOException::class.java) { source.read(ByteArray(2), 0, 2) }
        assertSame(error, retired.cause)
        assertEquals(NetworkRetryBudget.Failure.CANCELLED, NetworkRetryBudget.classify(retired))
        assertEquals(1, transport.closes)
        // A request cancelled before admission must not enter the wire.
        val unopened = Source(uri)
        val next = OriginRecoveryDataSource(unopened, gate, ::observe, playbackReadCancelled = { cancelled })
        assertThrows(InterruptedIOException::class.java) { next.open(spec) }
        assertNull(unopened.opened)
        val programme = gate.acquire(key, ::observe)
        assertFalse(programme.probe)
        gate.complete(programme, OriginRecoveryGate.Outcome.REACHABLE, observe())
    }

    @Test fun admissionDeadlineNeverCallsUpstreamAndCannotBeMistakenForTransportFailure() {
        val gate=OriginRecoveryGate(waitMs=40,cooldownMs=0)
        gate.complete(gate.acquire(key,::observe),OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,observe())
        val elected=gate.acquire(key,::observe)
        val upstream=Source(uri)
        val waiting=wrap(upstream,gate)
        val error=assertThrows(OriginAdmissionException::class.java){waiting.open(spec)}
        assertEquals(OriginAdmissionReason.DEADLINE,error.reason)
        assertFalse(NetworkRetryBudget.isTransportFailure(error))
        assertNull(upstream.opened)
        waiting.close()
        assertEquals(0,upstream.closes)
        gate.complete(elected,OriginRecoveryGate.Outcome.REACHABLE,observe())
        assertFalse(gate.acquire(key,::observe).probe)
    }

    @Test fun postRequestsNeverParticipateInMediaRecoveryAdmission() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        gate.complete(gate.acquire(key, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val source = Source(uri)
        val wrapped = wrap(source, gate, true)
        val post = DataSpec.Builder().setUri(uri).setHttpMethod(DataSpec.HTTP_METHOD_POST).build()
        assertEquals(2L, wrapped.open(post))
        wrapped.close()
        assertSame(post, source.opened)
        assertTrue(gate.acquire(key, ::observe).probe)
    }
    @Test fun failedCloseWithoutProgressKeepsProbeUntilCloseAndNewRecovery() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        gate.complete(gate.acquire(key, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val source = Source(uri)
        val probe = wrap(source, gate)
        probe.open(spec)
        source.closeFailure = java.io.IOException("fixture close failure")
        assertThrows(java.io.IOException::class.java) { probe.close() }
        assertThrows(ConnectException::class.java) { gate.acquire(key, ::observe, speculative = true) }
        source.closeFailure = null
        probe.close()
        assertEquals(2, source.closes)
        // A verified close without a body byte does not establish reachability.
        assertThrows(ConnectException::class.java) { gate.acquire(key, ::observe, speculative = true) }
        val retry = wrap(Source(uri), gate)
        retry.open(spec)
        assertEquals(2, retry.read(ByteArray(2), 0, 2))
        retry.close()
        assertFalse(gate.acquire(key, ::observe).probe)
    }

    @Test fun providerWrapperRetainsFailedCloseOwnerUntilActualRetry() {
        val source=Source(Uri.parse("http://fixture/media.m4s"))
        val transport=PlanRMediaTransport.Source(DataSource.Factory { source },"fixture",emptyMap(),PlanRMediaTransport.SourceSession())
        val gate=OriginRecoveryGate(cooldownMs=0,waitMs=40)
        val origin="http://fixture:80"
        gate.complete(gate.acquire(origin,::observe),OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,observe())
        val wrapped=OriginRecoveryDataSource(transport,gate,::observe)
        val recording=DiagnosticLogs::class.java.getDeclaredField("recording").apply{isAccessible=true}
        val original=recording.getBoolean(DiagnosticLogs)
        org.robolectric.shadows.ShadowLog.clear()
        recording.setBoolean(DiagnosticLogs,true)
        try {
            wrapped.open(DataSpec.Builder().setUri(Uri.parse("http://fixture/media.m4s")).build())
            source.closeFailure=java.io.IOException("fixture provider close error")
            assertThrows(java.io.IOException::class.java){wrapped.close()}
            assertThrows(OriginAdmissionException::class.java){gate.acquire(origin,::observe)}
            assertEquals(1,source.closes)
            source.closeFailure=null
            wrapped.close()
            assertEquals(2,source.closes)
            assertTrue(gate.acquire(origin,::observe).probe)
            val messages=org.robolectric.shadows.ShadowLog.getLogsForTag("PitwallPlayback").map{it.msg}
            val close=messages.filter{it.startsWith("A2_PROVIDER_CLOSE ")}
            assertEquals(2,close.size)
            assertTrue(close.first().endsWith("confirmed=false"))
            assertEquals(close.first().replace("confirmed=false","confirmed=true"),close.last())
            val provider=messages.single{it.startsWith("A2_PROVIDER_REQUEST ")}
            val id=Regex("id=([0-9]+)").find(provider)!!.groupValues[1]
            assertTrue(provider.contains("wire=RESPONSE_OBSERVED"))
            assertTrue(messages.any{it.startsWith("A2_MEDIA_REQUEST id=$id ")&&it.contains("event=CLOSE_UNCONFIRMED")})
            assertTrue(messages.any{it.startsWith("A2_MEDIA_REQUEST id=$id ")&&it.contains("event=CLOSED")})
        }finally{recording.setBoolean(DiagnosticLogs,original)}
    }

    @Test fun benchmarkDoesNotSealFailedProviderCloseAsRetired() {
        val attempt=PlanVTransportAttempt(0,PlanVTransportArm.STANDARD,0,42,"fixture",AtomicLong())
        val source=Source(Uri.parse("http://fixture/media.m4s"))
        try {
            val trial=PlanRProduction.compare(PlanRProductionProfile.STANDARD,attempt)
            PlanRMediaTransport.beginComparison(trial)
            val transport=PlanRMediaTransport.Source(DataSource.Factory { source },"fixture",emptyMap(),PlanRMediaTransport.SourceSession())
            transport.open(DataSpec.Builder().setUri(Uri.parse("http://fixture/media.m4s")).build())
            assertEquals(1L,attempt.unfinished())
            source.closeFailure=java.io.IOException("fixture close failure")
            assertThrows(java.io.IOException::class.java){transport.close()}
            assertEquals(1L,attempt.unfinished())
            assertEquals(0,attempt.snapshot().getJSONArray("requests").length())
            source.closeFailure=null
            transport.close()
            transport.close()
            assertEquals(0L,attempt.unfinished())
            assertEquals(1,attempt.snapshot().getJSONArray("requests").length())
            assertEquals(2,source.closes)
        }finally{PlanRProduction.reset();PlanRMediaTransport.retireComparison()}
    }

    @Test fun optionalProviderSlotsNeverBlockForegroundAndHoldUntilConfirmedClose() {
        val slots=SpeculativeRequestSlots(2)
        val gate=OriginRecoveryGate(cooldownMs=0)
        fun optional(source:Source)=OriginRecoveryDataSource(source,gate,::observe,true,optionalSlots=slots)
        val firstSource=Source(uri)
        val first=optional(firstSource);val second=optional(Source(uri))
        val declined=Source(uri);val third=optional(declined)
        val foreground=OriginRecoveryDataSource(Source(uri),gate,::observe,optionalSlots=slots)
        try {
            first.open(spec);second.open(spec)
            assertEquals(2,slots.active())
            assertEquals(OriginAdmissionReason.SPECULATIVE_CAPACITY,
                assertThrows(OriginAdmissionException::class.java){third.open(spec)}.reason)
            assertNull(declined.opened)
            assertEquals(2L,foreground.open(spec));foreground.close()
            firstSource.closeFailure=java.io.IOException("fixture close")
            assertThrows(java.io.IOException::class.java){first.close()}
            assertEquals(2,slots.active())
            firstSource.closeFailure=null;first.close()
            third.open(spec);assertEquals(2,slots.active())
        }finally{firstSource.closeFailure=null;first.close();second.close();third.close();foreground.close()}
        assertEquals(0,slots.active())
    }

    @Test fun firstByteReleasesAdmissionAndLaterFailureStartsNewRecovery() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        gate.complete(gate.acquire(key, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val upstream = Source(uri)
        val probe = wrap(upstream, gate)
        probe.open(spec)
        assertThrows(ConnectException::class.java) { gate.acquire(key, ::observe, speculative = true) }
        assertEquals(2, probe.read(ByteArray(2), 0, 2))
        assertFalse(gate.acquire(key, ::observe).probe)
        val timeout = SocketTimeoutException("later failure")
        upstream.onRead = timeout
        assertSame(timeout, assertThrows(SocketTimeoutException::class.java) { probe.read(ByteArray(2), 0, 2) })
        assertEquals(1, upstream.closes)
        assertThrows(ConnectException::class.java) { gate.acquire(key, ::observe, speculative = true) }
        assertTrue(gate.acquire(key, ::observe).probe)
    }

    @Test fun mandatoryWaiterProceedsOnBodyProgressBeforeProbeClose() {
        val gate = OriginRecoveryGate(waitMs = 4_000, cooldownMs = 0)
        gate.complete(gate.acquire(key, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val upstream = Source(uri)
        val probe = wrap(upstream, gate)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            probe.open(spec)
            val waiter = pool.submit<OriginRecoveryGate.Permit> { gate.acquire(key, ::observe) }
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
            while (gate.waitingCount(key) == 0 && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(1, gate.waitingCount(key))
            assertFalse(waiter.isDone)
            assertEquals(2, probe.read(ByteArray(2), 0, 2))
            assertFalse(waiter.get(2, java.util.concurrent.TimeUnit.SECONDS).probe)
            assertEquals(0, upstream.closes)
        } finally {
            probe.close()
            pool.shutdownNow()
        }
    }

    @Test fun staleProbeProgressCannotClearNewNetworkOutage() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        var seq = 0L
        fun observation(network: Long) = OriginRecoveryGate.Observation(++seq, network)
        gate.complete(gate.acquire(key, { observation(1) }), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observation(1))
        val old = gate.acquire(key, { observation(1) })
        gate.complete(gate.acquire(key, { observation(2) }), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observation(2))
        gate.progressed(old, observation(2))
        assertThrows(ConnectException::class.java) { gate.acquire(key, { observation(2) }, speculative = true) }
        assertTrue(gate.acquire(key, { observation(2) }).probe)
    }

    @Test fun realMedia3RedirectKeepsLogicalOriginProbeUntilBodyProgress() {
        // Two loopback origins, actual DefaultHttpDataSource redirect, no F1 credentials.
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val destination = java.net.ServerSocket(0, 1, loopback)
        val redirect = java.net.ServerSocket(0, 1, loopback)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        fun respond(server: java.net.ServerSocket, response: String) =
            workers.submit {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) { val line = reader.readLine() ?: break; if (line.isEmpty()) break }
                    socket.getOutputStream().apply { write(response.toByteArray(Charsets.US_ASCII)); flush() }
                }
            }
        val target = "http://127.0.0.1:${destination.localPort}/media"
        val source = "http://127.0.0.1:${redirect.localPort}/redirect"
        val originalKey = "http://127.0.0.1:${redirect.localPort}"
        val gate = OriginRecoveryGate(cooldownMs = 0)
        gate.complete(gate.acquire(originalKey, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val initial = respond(redirect, "HTTP/1.1 302 Found\r\nLocation: $target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        val final = respond(destination, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nAB")
        val upstream = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(3000).setReadTimeoutMs(3000).createDataSource()
        val probe = OriginRecoveryDataSource(upstream, gate, ::observe)
        try {
            val request = DataSpec.Builder().setUri(Uri.parse(source)).build()
            assertEquals(2L, probe.open(request))
            assertEquals(target, probe.uri.toString())
            val replacement = OriginRecoveryDataSource(
                androidx.media3.datasource.DefaultHttpDataSource.Factory().createDataSource(), gate, ::observe, true)
            try { assertThrows(ConnectException::class.java) { replacement.open(request) } }
            finally { replacement.close() }
            val bytes = ByteArray(2)
            var count = 0
            while (count < bytes.size) {
                val n = probe.read(bytes, count, bytes.size - count)
                assertTrue(n > 0)
                count += n
            }
            assertArrayEquals(byteArrayOf(65, 66), bytes)
            assertFalse(gate.acquire(originalKey, ::observe, speculative = true).probe)
            probe.close()
            assertFalse(gate.acquire(originalKey, ::observe).probe)
            initial.get(5, java.util.concurrent.TimeUnit.SECONDS)
            final.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            probe.close()
            redirect.close(); destination.close(); workers.shutdownNow()
        }
    }

    @Test fun eightRealMedia3RequestsRecoverAfterSharedOriginTimeoutWithoutProbeHerd() {
        val loopback=java.net.InetAddress.getByName("127.0.0.1")
        val gate=OriginRecoveryGate(waitMs=10_000,cooldownMs=0)
        val pool=java.util.concurrent.Executors.newFixedThreadPool(8)
        val serverPool=java.util.concurrent.Executors.newFixedThreadPool(9)
        val firstAccepted=java.util.concurrent.CountDownLatch(1)
        val releaseFirst=java.util.concurrent.CountDownLatch(1)
        val accepted=java.util.concurrent.atomic.AtomicInteger()
        java.net.ServerSocket(0,16,loopback).use { server->
            server.soTimeout=12_000
            val address="http://127.0.0.1:${server.localPort}"
            val request=DataSpec.Builder().setUri(Uri.parse("$address/media")).build()
            fun source(timeout:Int=5_000)=OriginRecoveryDataSource(
                androidx.media3.datasource.DefaultHttpDataSource.Factory()
                    .setConnectTimeoutMs(timeout).setReadTimeoutMs(timeout).createDataSource(),gate,::observe)
            fun readHeaders(socket:java.net.Socket){
                socket.soTimeout=5_000
                val reader=socket.getInputStream().bufferedReader()
                while(true){val line=reader.readLine()?:break;if(line.isEmpty())break}
            }
            fun response(socket:java.net.Socket,body:String,code:String="200 OK"){
                socket.getOutputStream().apply {
                    write(("HTTP/1.1 $code\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"+body).toByteArray(Charsets.US_ASCII))
                    flush()
                }
            }
            try {
                // Establish the outage through an actual read timeout, not
                // by manually putting a fabricated failure into the gate.
                val timeout=serverPool.submit {
                    server.accept().use { socket->readHeaders(socket);Thread.sleep(700) }
                }
                val failed=source(200)
                try {
                    val error=assertThrows(java.io.IOException::class.java){failed.open(request)}
                    assertTrue("real transport timeout classified transient",NetworkRetryBudget.isTransient(error))
                } finally { failed.close() }
                timeout.get(3,java.util.concurrent.TimeUnit.SECONDS)
                // While the first real recovery socket has no response,
                // all other foreground requests must remain at admission.
                val acceptor=serverPool.submit {
                    val handlers=(1..8).map {
                        val socket=server.accept()
                        val index=accepted.incrementAndGet()
                        serverPool.submit {
                            socket.use {
                                readHeaders(it)
                                if(index==1){
                                    firstAccepted.countDown()
                                    check(releaseFirst.await(4,java.util.concurrent.TimeUnit.SECONDS))
                                }
                                response(it,"AB")
                            }
                        }
                    }
                    handlers.forEach{it.get(6,java.util.concurrent.TimeUnit.SECONDS)}
                }
                val futures=(1..8).map {
                    pool.submit {
                        val ds=source()
                        try {
                            assertEquals(2L,ds.open(request))
                            val bytes=ByteArray(2);var offset=0
                            while(offset<bytes.size){
                                val n=ds.read(bytes,offset,bytes.size-offset)
                                assertTrue(n>0);offset+=n
                            }
                            assertArrayEquals(byteArrayOf(65,66),bytes)
                        } finally { ds.close() }
                    }
                }
                assertTrue(firstAccepted.await(3,java.util.concurrent.TimeUnit.SECONDS))
                val end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
                while(gate.waitingCount(address)<7&&System.nanoTime()<end)Thread.sleep(5)
                assertEquals(7,gate.waitingCount(address))
                assertEquals("one real socket during recovery",1,accepted.get())
                releaseFirst.countDown()
                futures.forEach{it.get(10,java.util.concurrent.TimeUnit.SECONDS)}
                acceptor.get(10,java.util.concurrent.TimeUnit.SECONDS)
                assertEquals(8,accepted.get())
                assertEquals(0,gate.waitingCount(address))
                // An explicit authorization response must retain the real
                // HTTP error and cannot create a transport-outage probe.
                val auth=serverPool.submit{server.accept().use{readHeaders(it);response(it,"","401 Unauthorized")}}
                val denied=source()
                try{
                    val error=assertThrows(androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException::class.java){denied.open(request)}
                    assertEquals(401,error.responseCode)
                    assertFalse(NetworkRetryBudget.isTransient(error))
                }finally{denied.close()}
                auth.get(5,java.util.concurrent.TimeUnit.SECONDS)
                assertFalse(gate.acquire(address,::observe).probe)
            } finally {
                releaseFirst.countDown()
                pool.shutdownNow();serverPool.shutdownNow()
            }
        }
    }

}

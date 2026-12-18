package app.grandvisor

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SceneGraphicsOwners
import app.grandvisor.scene.SurfaceDecoderSceneInstrumentationTest
import app.grandvisor.tiled.ArchiveStartupPlaybackAndroidTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Nonshipping cross-route ownership proof: 120s publication, 600s research.
 * Run real existing production
 * fixtures in one instrumentation process without a process restart between
 * transitions. The protected device and F1 entitlement path remain separate
 * physical acceptance. This is clear synthetic media, not a device benchmark. */
@RunWith(AndroidJUnit4::class)
class R4RouteOwnershipSoakAndroidTest {
    @Test fun repeatedRendererSeekArchiveAndCastOwnershipRetirement(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val ledger=SceneGraphicsOwners.process
        val initialIds=ledger.snapshot().keys
        val initialFailures=ledger.retirementFailureCount()
        val initialAllocatorOwners=Media3MemoryOwners.snapshot().first
        val begin=SystemClock.elapsedRealtime()
        val duration=when(InstrumentationRegistry.getArguments().getString("routeSoakSeconds")?:"600"){
            "60"->60_000L
            "120"->120_000L
            "600"->600_000L
            else->error("Unrecognized route ownership duration")
        }
        val cycleCounter=java.util.concurrent.atomic.AtomicInteger()
        val peak=java.util.concurrent.atomic.AtomicInteger()
        val samplingFailure=java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val sampler=java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        fun sample(stage:String){
            val fields=ProcessMemoryDiagnostic.sample(context)
            val pss=Regex("pssKiB=([0-9]+)").find(fields)?.groupValues?.get(1)?.toInt() ?: error("Missing PSS")
            val peakPss=peak.updateAndGet{maxOf(it,pss)}
            Log.i("PitwallR4Soak","cycle=${cycleCounter.get()} stage=$stage elapsedMs=${SystemClock.elapsedRealtime()-begin} peakPssKiB=$peakPss $fields")
        }
        fun settle(){
            val deadline=SystemClock.elapsedRealtime()+15_000L
            while(SystemClock.elapsedRealtime()<deadline && (ledger.snapshot().keys.any{it !in initialIds} ||
                Media3MemoryOwners.snapshot().first>initialAllocatorOwners)) Thread.sleep(50)
            assertTrue("Retired EGL owners retained",ledger.snapshot().keys.all{it in initialIds})
            assertEquals("Unverified graphics retirement",initialFailures,ledger.retirementFailureCount())
            assertTrue("Retired allocator owner retained",Media3MemoryOwners.snapshot().first<=initialAllocatorOwners)
        }
        sample("baseline")
        sampler.scheduleWithFixedDelay({try{sample("active-sample")}catch(t:Throwable){samplingFailure.compareAndSet(null,t)}},5,20,java.util.concurrent.TimeUnit.SECONDS)
        try { do {
            Log.i("PitwallR4Stage","cycle=${cycleCounter.get()} stage=layout-panel-begin")
            HudPanelParityAndroidTest().actualTowerScrollMapTapHoldDpadAndPanelRecreation()
            settle();sample("layout-panel-retired")
            Log.i("PitwallR4Stage","cycle=${cycleCounter.get()} stage=video-surface-begin")
            SurfaceDecoderSceneInstrumentationTest().oneDecoderSurfaceLayerMaintainsCameraIdentityAcrossLayoutReconfiguration()
            settle();sample("video-surface-retired")
            Log.i("PitwallR4Stage","cycle=${cycleCounter.get()} stage=archive-decoder-begin")
            ArchiveStartupPlaybackAndroidTest().visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder()
            settle();sample("archive-decoder-retired")
            Log.i("PitwallR4Stage","cycle=${cycleCounter.get()} stage=cast-route-begin")
            ArchiveStartupPlaybackAndroidTest().appScreenOffAndStopRetireArchiveNativeAndBakedOwnersEvenOnProducerFailure()
            settle();sample("cast-route-retired")
            samplingFailure.get()?.let{throw AssertionError("Active memory sampling failed",it)}
            cycleCounter.incrementAndGet()
        } while(SystemClock.elapsedRealtime()-begin<duration || cycleCounter.get()<2)
        } finally {
            sampler.shutdownNow()
            check(sampler.awaitTermination(15,java.util.concurrent.TimeUnit.SECONDS))
        }
        val cycles=cycleCounter.get()
        assertTrue("Need repeated full lifecycle cycles",cycles>=2)
        settle();sample("settled")
        Log.i("PitwallR4Soak","R4_ROUTE_SOAK_COMPLETE cycles=$cycles elapsedMs=${SystemClock.elapsedRealtime()-begin} peakPssKiB=${peak.get()} requestedMs=$duration")
    }
}

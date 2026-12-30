package app.grandvisor

import app.grandvisor.tiled.ArchiveFragmentFlights
import app.grandvisor.tiled.ArchiveResponseFreshness
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test

class A12PreparationTest {
    @Test fun asynchronousReceiptsWakeSetupAndRecheckOwnership() = runBlocking {
        var valid = true
        var attempts = 0
        val receipts = mutableListOf<CompletableDeferred<Boolean>>()
        val result = A12Preparation.await(listOf(1, 2), { valid }, { true }, { lane, receipt ->
            receipts.add(receipt)
            attempts++
            if (lane == 1) launch {
                valid = false
                receipt.complete(true)
            }
            true
        }, { error("Stale owner must not verify") })
        assertFalse(result)
        assertEquals(2, attempts)
        assertTrue(receipts.last().isCancelled)
    }

    @Test fun seekRecoveryAndCapacityRejectionDoNotLoseTheTrial() = runBlocking {
        var now=0L
        var calls=0
        val recovery=CameraRecovery()
        recovery.withdraw(0,"IDENTITY")
        assertTrue(A12Preparation.await(listOf(63),{true},
            { recovery.sample(now,null,CameraLevel.MOVING)>=CameraLevel.COMPRESSED },
            { _,receipt ->
                assertTrue(now>=4_000L)
                ++calls>=2 && receipt.complete(true)
            },{ true },{now},{now+=500L}))
        assertEquals(2,calls)
    }

    @Test fun oneReceiptDoesNotReleaseBatchAndExpiredParentNeedsNewReceipts() = runBlocking {
        var now=0L
        val requested=mutableListOf<Int>()
        val slow=CompletableDeferred<Boolean>()
        var delayed:CompletableDeferred<Boolean>?=null
        var proofs=0
        assertTrue(A12Preparation.await(listOf(11,22),{true},{true},
            { lane,receipt ->
                requested.add(lane)
                if (lane==22 && delayed==null) delayed=receipt else receipt.complete(true)
                true
            },{
                assertTrue(slow.isCompleted)
                ++proofs>=2
            },{now},{
                now+=125L
                slow.complete(true)
                delayed?.complete(true)
            }))
        assertEquals(listOf(11,22,11,22),requested)
        assertEquals(2,proofs)
    }

    @Test fun cancellationAndTimeoutNeverPromoteUnconfirmedWork() = runBlocking {
        for (cancel in listOf(true,false)) {
            var now=0L
            val workers=mutableListOf<CompletableDeferred<Boolean>>()
            assertFalse(A12Preparation.await(listOf(1),{ !cancel || now==0L },{true},
                { _,receipt -> workers.add(receipt);true },
                { error("No receipt") },{now},{now+=125L}))
            assertTrue(workers.isNotEmpty())
            assertTrue(workers.all { it.isCancelled })
            assertEquals(if (cancel) 125L else A12Preparation.SETUP_MS,now)
        }
    }

    @Test fun knownBodyFlightWaiterReservationAndHistoryCannotQualifyForMetadataOnly() {
        var now=0L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=cache.scope("ua","auth","ent")
        val ticket=scope.fragmentTicket()!!
        val key=FiniteArchiveMetadataReuse.FragmentKey("video",0,1,"init",1_000L,1_000L,0)
        val body=key.body()
        val flights=checkNotNull(scope.activeTransfers())
        val transfer=ArchiveFragmentFlights.Key(key,"net","driver",1_000L)
        assertTrue(scope.vacantForTrial(body))
        val producer=checkNotNull(flights.publish(transfer))
        assertFalse(scope.vacantForTrial(body))
        val consumer=checkNotNull(flights.join(transfer,1L))
        producer.finish(byteArrayOf(1),ArchiveResponseFreshness.Outcome.FRESH,"net")
        assertFalse(scope.vacantForTrial(body))
        assertNotNull(consumer.take(100L))
        assertTrue(scope.vacantForTrial(body))
        scope.fragment(key,8L,"net")
        checkNotNull(scope.reserveEarly(key,ticket,"net",1L)).use {
            assertFalse(scope.vacantForTrial(body))
        }
        assertTrue(scope.rememberReplayFragment(key,byteArrayOf(1),100L,8L,ticket,"net",false))
        assertFalse(scope.vacantForTrial(body))
        now=120L
        assertNull(scope.fragment(key,8L,"net"))
        assertFalse(scope.vacantForTrial(body))
        assertTrue(scope.vacantForTrial(body.copy(startUs=2_000L)))
        cache.clear()
        assertFalse(scope.vacantForTrial(body.copy(startUs=2_000L)))
    }
}

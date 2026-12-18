package app.grandvisor.tiled

import app.grandvisor.OptionalGroupReceipt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class OptionalGroupReceiptTest {
    @Test fun newSeekGenerationNeverJoinsOrPromotesOldSameNumberFlight(){
        val flights=ArchiveSegmentSingleFlight()
        val entered=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val old=app.grandvisor.OptionalGroupReceipt()
        val executor=java.util.concurrent.Executors.newFixedThreadPool(2)
        try{
            val oldWork=executor.submit{flights.run(42,old,generation=1){entered.countDown();release.await()}}
            assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            val newWork=executor.submit<Boolean>{var ran=false
                flights.run(42,generation=2){ran=true};ran}
            assertTrue(newWork.get(2,java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(old.isPromoted())
            release.countDown();oldWork.get(2,java.util.concurrent.TimeUnit.SECONDS)
        }finally{release.countDown();executor.shutdownNow();flights.close()}
    }

    @Test fun explicitRetirementIsNotProofUntilOwnerSealedAndOnlyForCancellation() {
        val receipt = OptionalGroupReceipt()
        receipt.retire()
        assertFalse(receipt.expectedRetired("CANCELLED_CALL"))
        val flight = ArchiveSegmentSingleFlight()
        flight.run(1, receipt) { }
        assertTrue(receipt.expectedRetired("CANCELLED_CALL"))
        assertTrue(receipt.expectedRetired("INTERRUPTED_IO"))
        assertFalse(receipt.expectedRetired("SOCKET_TIMEOUT"))
        assertFalse(receipt.expectedRetired("PARTIAL"))
    }

    @Test fun separateOptionalJoinDoesNotBecomeMandatory() {
        val first=OptionalGroupReceipt()
        val second=OptionalGroupReceipt()
        val entered=CountDownLatch(1)
        val joined=CountDownLatch(1)
        val release=CountDownLatch(1)
        val pool=Executors.newFixedThreadPool(2)
        val registrations=java.util.concurrent.atomic.AtomicInteger()
        val flight=ArchiveSegmentSingleFlight { if(registrations.incrementAndGet()==2)joined.countDown() }
        try {
            val producer=pool.submit { flight.run(1,first){entered.countDown();release.await()} }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val consumer=pool.submit { flight.run(1,second){fail("must join exact group")} }
            assertTrue(joined.await(2,TimeUnit.SECONDS))
            assertFalse(first.isPromoted())
            release.countDown()
            producer.get(2,TimeUnit.SECONDS);consumer.get(2,TimeUnit.SECONDS)
        }finally {release.countDown();pool.shutdownNow()}
    }

    @Test fun foregroundJoinAfterRetirePreventsRetiredOptionalProof() {
        val receipt = OptionalGroupReceipt()
        val entered = CountDownLatch(1)
        val joined = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        var registrations = 0
        val flight = ArchiveSegmentSingleFlight {
            synchronized(receipt) { if (++registrations == 2) joined.countDown() }
        }
        try {
            val producer = pool.submit { flight.run(1, receipt) { entered.countDown(); release.await() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            receipt.retire()
            assertFalse(receipt.expectedRetired("INTERRUPTED_IO"))
            val consumer = pool.submit { flight.run(1) { fail("joined group must not re-fetch") } }
            assertTrue(joined.await(2, TimeUnit.SECONDS))
            release.countDown()
            producer.get(2, TimeUnit.SECONDS)
            consumer.get(2, TimeUnit.SECONDS)
            assertFalse(receipt.expectedRetired("INTERRUPTED_IO"))
        } finally { release.countDown(); pool.shutdownNow() }
    }
}

package app.grandvisor

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class A2MediaAdmissionClassificationTest {
    @Test fun preWireAdmissionIsNotATransportFailureAndRetryContractIsRetained() {
        for(reason in OriginAdmissionReason.entries){
            val error=IOException("wrapper",OriginAdmissionException(reason,"fixture"))
            assertTrue(NetworkRetryBudget.isTransient(error))
            assertFalse(NetworkRetryBudget.isTransportFailure(error))
            assertEquals(1000L,NetworkRetryBudget.delayFor(error,1)!!)
        }
        val deadline=OriginAdmissionException(OriginAdmissionReason.DEADLINE,"fixture")
        assertEquals(NetworkRetryBudget.Failure.ORIGIN_ADMISSION_DEADLINE,NetworkRetryBudget.classify(deadline))
        val speculative=OriginSpeculativeOverloadException()
        assertEquals(NetworkRetryBudget.Failure.ORIGIN_SPECULATIVE_DEFERRED,NetworkRetryBudget.classify(speculative))
        assertFalse(NetworkRetryBudget.isTransient(speculative))
        assertNull(NetworkRetryBudget.delayFor(speculative,1))
        val native=NativeMediaAdmissionException(-4L)
        assertEquals(NetworkRetryBudget.Failure.NATIVE_ADMISSION,NetworkRetryBudget.classify(native))
        assertFalse(NetworkRetryBudget.isTransportFailure(native))
        assertNull(NetworkRetryBudget.delayFor(native,1))
        assertEquals(NetworkRetryBudget.Failure.ADMISSION_CANCELLED,
            NetworkRetryBudget.classify(OriginAdmissionCancelledException()))
    }

    @Test fun localNativeFailuresNeverTriggerOutageOrCaptureRetry() {
        for ((error,kind) in listOf(NativeMediaRuntimeException(-8L) to NetworkRetryBudget.Failure.NATIVE_RUNTIME,
            NativeMediaRuntimeException(-9L) to NetworkRetryBudget.Failure.NATIVE_RUNTIME,
            NativeMediaRejectedException() to NetworkRetryBudget.Failure.NATIVE_REJECTED,
            NativeMediaUnknownIOException() to NetworkRetryBudget.Failure.NATIVE_IO_UNKNOWN)) {
            val wrapped=IOException("wrapper",error)
            assertEquals(kind,NetworkRetryBudget.classify(wrapped))
            assertFalse(NetworkRetryBudget.isTransportFailure(wrapped))
            assertNull(NetworkRetryBudget.delayFor(wrapped,1))
            assertFalse(app.grandvisor.tiled.CaptureFailure.from(wrapped).retryable)
        }
    }

    @Test fun confirmedNativeTransportIoUsesSameRetryBudgetWithoutGuessingDns(){
        val wrapped=IOException("wrapper",NativeMediaTransportIOException())
        assertEquals(NetworkRetryBudget.Failure.NATIVE_TRANSPORT_IO,NetworkRetryBudget.classify(wrapped))
        assertTrue(NetworkRetryBudget.isTransportFailure(wrapped))
        assertEquals(2000L,NetworkRetryBudget.delayFor(wrapped,2)!!)
        assertTrue(app.grandvisor.tiled.CaptureFailure.from(wrapped).retryable)
    }

    @Test fun actualNetworkErrorsStillClassifiedAndBackOff() {
        for((error,expected) in listOf(UnknownHostException() to NetworkRetryBudget.Failure.DNS,
            ConnectException() to NetworkRetryBudget.Failure.CONNECT,
            SocketTimeoutException() to NetworkRetryBudget.Failure.SOCKET_TIMEOUT)){
            assertEquals(expected,NetworkRetryBudget.classify(IOException("wrapper",error)))
            assertTrue(NetworkRetryBudget.isTransportFailure(error))
            assertEquals(2000L,NetworkRetryBudget.delayFor(error,2)!!)
        }
        val cancelled=OriginAdmissionCancelledException().apply{initCause(SocketTimeoutException())}
        assertFalse(NetworkRetryBudget.isTransportFailure(cancelled))
    }
}

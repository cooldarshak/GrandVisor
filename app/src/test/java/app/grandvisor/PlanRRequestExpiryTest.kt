package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanRRequestExpiryTest {
    @Test fun delayedWatchdogCannotRetireNextViewerRequest() {
        PlanRBenchmarkRequest.launch { _, _ -> error("expired") }
        val old = PlanRBenchmarkRequest.request
        assertTrue(PlanRBenchmarkRequest.expire(old))
        assertFalse(PlanRBenchmarkRequest.expire(old))
        PlanRBenchmarkRequest.launch { _, _ -> error("next") }
        assertFalse(PlanRBenchmarkRequest.expire(old))
        assertTrue(PlanRBenchmarkRequest.expire(PlanRBenchmarkRequest.request))
    }
}

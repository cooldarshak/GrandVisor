package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DefaultNetworkEpochTest {
    @Test fun noDefaultAtStartupAndLaterObservationNeverBecomesKnown() {
        val reducer=DefaultNetworkEpochReducer()
        val initial=reducer.observe()
        assertEquals(initial.snapshot,reducer.observed(0L))
        assertEquals(initial.snapshot,reducer.observed(null))
        val mobile=reducer.observed(42L)
        val noDefault=reducer.observed(0L)
        assertFalse(noDefault.known)
        assertNull(noDefault.handle)
        assertTrue(noDefault.generation>mobile.generation)
        val observed=reducer.observe()
        assertEquals(noDefault,observed.snapshot)
        assertTrue(observed.sequence>initial.sequence)
        assertEquals(noDefault,reducer.observed(null))
        assertTrue(reducer.observed(42L).generation>noDefault.generation)
    }

    @Test fun observationSequenceAndGenerationAreOneSnapshot() {
        val reducer=DefaultNetworkEpochReducer()
        reducer.observed(42)
        val first=reducer.observe()
        reducer.lost(42,null)
        val second=reducer.observe()
        reducer.observed(42)
        val third=reducer.observe()
        assertTrue(first.sequence<second.sequence&&second.sequence<third.sequence)
        assertTrue(first.snapshot.generation<second.snapshot.generation&&second.snapshot.generation<third.snapshot.generation)
        assertEquals(42L,first.snapshot.handle)
        assertFalse(second.snapshot.known)
        assertEquals(42L,third.snapshot.handle)
    }

    @Test fun sameHandleAfterConfirmedLossGetsNewGeneration() {
        val reducer = DefaultNetworkEpochReducer()
        assertFalse(reducer.snapshot().known)
        val first = reducer.observed(42)
        assertEquals(first, reducer.observed(42))
        val lost = reducer.lost(42, 0)
        assertFalse(lost.known)
        assertNull(lost.handle)
        assertTrue(lost.generation > first.generation)
        assertEquals(lost,reducer.observed(0L))
        assertEquals(lost,reducer.observed(null))
        val again = reducer.observed(42)
        assertTrue(again.generation > first.generation)
        assertTrue(again.generation > lost.generation)
        assertEquals(42L, again.handle)
    }

    @Test fun staleLossCannotRetireDifferentCurrentNetwork() {
        val reducer = DefaultNetworkEpochReducer()
        reducer.observed(1)
        val replacement = reducer.observed(2)
        assertEquals(replacement, reducer.lost(1, 2))
        assertEquals(replacement, reducer.lost(1, null))
        assertEquals(replacement, reducer.lost(1, 0L))
    }

    @Test fun registrationAndReadFailureStayUnknownUntilObserved() {
        val reducer = DefaultNetworkEpochReducer()
        val initial = reducer.unknown()
        assertFalse(initial.known)
        val available = reducer.observed(1)
        val unknown = reducer.unknown()
        assertFalse(unknown.known)
        assertNull(unknown.handle)
        assertTrue(unknown.generation > available.generation)
        assertEquals(unknown, reducer.unknown())
        assertTrue(reducer.observed(1).generation > unknown.generation)
    }

    @Test fun ambiguousLossDoesNotClaimNetworkStillUsable() {
        val reducer = DefaultNetworkEpochReducer()
        val available = reducer.observed(7)
        val ambiguous = reducer.lost(7, 7)
        assertFalse(ambiguous.known)
        assertTrue(ambiguous.generation > available.generation)
        assertTrue(reducer.observed(7).generation > ambiguous.generation)
    }
}

package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class ReplayPreparationOwnerTest {
    @Test fun staleCaptureAndViewerRecompositionCannotRetireActiveQueues() {
        val events = mutableListOf<Boolean>()
        val owner = ReplayPreparationOwner { events += it }
        val first = Any()
        val second = Any()
        owner.begin(first)
        owner.viewer(false)
        owner.begin(second)
        owner.finish(first,false)
        owner.viewer(true)
        owner.finish(second,true)
        assertEquals(listOf(true),events)
        owner.viewer(false)
        assertEquals(listOf(true,false),events)
    }

    @Test fun failedProofAndShutdownRevokeEarlyOwnership() {
        val events = mutableListOf<Boolean>()
        val owner = ReplayPreparationOwner { events += it }
        val capture = Any()
        owner.begin(capture)
        owner.finish(capture,false)
        owner.begin(capture)
        owner.close()
        owner.finish(capture,true)
        assertEquals(listOf(true,false,true,false),events)
    }
}

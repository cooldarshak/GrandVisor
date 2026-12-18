package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class StagedPlaybackOwnerTest {
    @Test fun descriptorIsOwnedBeforeAnyFallibleConfiguration() {
        val descriptor=Any()
        val owners=mutableListOf<Any>()
        val problem=IllegalStateException("setup")
        val error=runCatching {
            configureStagedPlaybackOwner(descriptor,{owners.add(it)}) {
                assertSame(descriptor,owners.single())
                throw problem
            }
        }.exceptionOrNull()
        assertSame(problem,error)
        assertSame(descriptor,owners.single())
    }

    @Test fun unregisteredOwnerRetiresExactlyOnceOnFailure() {
        val owner=Any()
        val problem=IllegalStateException("setup")
        val close=IllegalStateException("retirement")
        var releases=0
        val error=runCatching {
            configureNewPlaybackOwner(owner, { assertSame(owner,it);releases++;throw close }) {
                throw problem
            }
        }.exceptionOrNull()
        assertSame(problem,error)
        assertSame(close,problem.suppressed.single())
        assertEquals(1,releases)
        assertSame(owner, configureNewPlaybackOwner(owner,{releases++}){})
        assertEquals(1,releases)
    }
}

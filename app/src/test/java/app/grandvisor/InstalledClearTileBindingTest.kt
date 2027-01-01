package app.grandvisor
import app.grandvisor.tiled.ArchiveCompositionStartup
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class InstalledClearTileBindingTest {
    @Test fun rollingProbeHoldsOnlyPureResizesWithTheSameSurvivingIdentities() {
        val original = listOf(1 to "main", 2 to "ver", 3 to "ham")
        val binding = InstalledClearTileBinding(original.map { it.second }, original)
        assertTrue(binding.canHoldForResize(original + (4 to "had")))
        assertTrue(binding.canHoldForResize(original.take(2)))
        assertFalse(binding.canHoldForResize(original.take(1)))
        assertFalse(binding.canHoldForResize(original + (4 to "ham")))
        assertFalse(binding.canHoldForResize(original + (2 to "had")))
        assertFalse(binding.canHoldForResize(original.dropLast(1) + listOf(4 to "ham", 5 to "had")))
        assertFalse(binding.canHoldForResize(listOf(1 to "main", 2 to "ham")))
        assertFalse(binding.canHoldForResize(original.take(2) + (4 to "had")))
        assertNull(binding.source(4, "had"))
    }

    @Test fun spliceSeekAcceptsReorderedFinalFeedsAndRejectsSupersededMappings() {
        val final = listOf("main", "leclerc")
        assertTrue(archiveSeekMatchesSelection(final.reversed(), final))
        assertFalse(archiveSeekMatchesSelection(final, listOf("main", "norris")))
        assertFalse(archiveSeekMatchesSelection(final, final + listOf("norris", "verstappen")))
        assertFalse(archiveSeekMatchesSelection(listOf("main", "main"), final))
    }

    @Test fun removedSurvivorCanRelayoutButRetargetedTileCannotRelabelCurrentAtlas() {
        val binding = InstalledClearTileBinding(listOf("main","nor","ver"), listOf(2 to "ver",3 to "main",4 to "nor"))
        assertEquals(0,binding.source(3,"main"))
        assertEquals(2,binding.source(2,"ver"))
        assertTrue(binding.matches(listOf(3 to "main")))
        assertFalse(binding.matches(listOf(3 to "nor")))
        assertNull(binding.source(3,"nor"))
        assertNull(binding.source(999,"main"))
    }
    @Test fun rollingAndFiniteUseExactTileIdentityEvenWhenEveryRequestedLabelAlreadyExists() {
        val labels=listOf("main","driver-a","driver-b")
        val binding=InstalledClearTileBinding(labels,listOf(10 to "main",20 to "driver-a",30 to "driver-b"))
        val swapped=listOf(10 to "main",20 to "driver-b",30 to "driver-a")
        assertTrue(swapped.all{it.second in labels})
        assertFalse(binding.matches(swapped))
        assertEquals(listOf(0,null,null),swapped.map{(id,label)->binding.source(id,label)})
        val coordinator=SelectionTransitionCoordinator<InstalledClearTileBinding,List<Pair<Int,String>>>()
        coordinator.publishInstalled(binding)
        val token=coordinator.begin(binding,swapped)
        assertTrue(coordinator.accept(token))
        assertSame(binding,coordinator.installed)
        val replacement=InstalledClearTileBinding(labels,swapped)
        coordinator.publishInstalled(replacement)
        assertTrue(replacement.matches(swapped))
        assertEquals(listOf(0,2,1),swapped.map{(id,label)->replacement.source(id,label)})
    }
    @Test fun missingOrDuplicateInstalledIdentityCannotBePublished() {
        assertThrows(IllegalArgumentException::class.java) {
            InstalledClearTileBinding(listOf("a","b"), listOf(0 to "a",0 to "b"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstalledClearTileBinding(listOf("a","b"),listOf(0 to "a",1 to "a"))
        }
    }

    @Test fun suppressedReservedBindingExposesOnlyTheProgrammeIdentity() {
        val binding = InstalledClearTileBinding.suppressedReservedProgramme(listOf("main", "driver"), 7, "main")
        assertEquals(0, binding.source(7, "main"))
        assertNull(binding.source(7, "driver"))
        assertNull(binding.source(8, "driver"))
        assertFalse(binding.matches(listOf(7 to "main", 8 to "driver")))
        assertThrows(IllegalArgumentException::class.java) {
            InstalledClearTileBinding(listOf("main", "driver"), listOf(7 to "main"))
        }
        for (bad in listOf(emptyList(), listOf("main"), listOf("main", "main"),
            listOf("main", "driver", "other"))) {
            assertThrows(IllegalArgumentException::class.java) {
                InstalledClearTileBinding.suppressedReservedProgramme(bad, 7, "main")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            InstalledClearTileBinding.suppressedReservedProgramme(listOf("driver", "main"), 7, "main")
        }
    }

    @Test fun invalidCandidateMappingFailsBeforeTheIncumbentDecoderIsTouched() = runBlocking {
        var disposed = false
        val startup = ArchiveCompositionStartup()
        try {
            startup.start(preflight = { listOf("main", "other") },
                beforeRelease = { labels -> InstalledClearTileBinding(labels, listOf(1 to "main", 1 to "other")); Unit },
                releaseSources = { fail("Invalid mapping released the incumbent") },
                replaceHost = { fail("Invalid mapping replaced the incumbent") },
                restoreSources = { fail("Untouched incumbent must not be rebuilt") },
                dispose = { disposed = true })
            fail("Invalid mapping was accepted")
        } catch (_: IllegalArgumentException) { }
        assertFalse(startup.sourceDecodersTouched)
        assertTrue(disposed)
    }
}

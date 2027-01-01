package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveDashSegmentSelectorTest {
    @Test fun reservedSingleProgrammeIsOptInAndAdvancesInOrder() {
        val candidates = listOf(candidate(10, 0), candidate(11, 1_000_000), candidate(12, 2_000_000))
        val indexed = ArchiveDashSegmentSelector.IndexedWindow(longArrayOf(0, 1_000_000, 2_000_000))
        assertNull(ArchiveDashSegmentSelector.selectAligned(listOf(candidates), 1_200_000, null, 0))
        assertNull(ArchiveDashSegmentSelector.selectIndexed(listOf(indexed), 1_200_000, null, 0))
        assertEquals(listOf(11L), ArchiveDashSegmentSelector.selectAligned(
            listOf(candidates), 1_200_000, null, 0, allowSingle = true)?.map { it.number })
        assertEquals(listOf(1L), ArchiveDashSegmentSelector.selectIndexed(
            listOf(indexed), 1_200_000, null, 0, allowSingle = true)?.map { it.number })
        assertEquals(listOf(12L), ArchiveDashSegmentSelector.selectAligned(
            listOf(candidates), 1_800_000, 1_000_000, 0, allowSingle = true)?.map { it.number })
        assertEquals(listOf(2L), ArchiveDashSegmentSelector.selectIndexed(
            listOf(indexed), 1_800_000, 1_000_000, 0, allowSingle = true)?.map { it.number })
        assertNull(ArchiveDashSegmentSelector.selectAligned(emptyList(), 0, null, 0, allowSingle = true))
        assertNull(ArchiveDashSegmentSelector.selectIndexed(emptyList(), 0, null, 0, allowSingle = true))
    }

    @Test
    fun selectsTheSegmentNearestTheCurrentArchivePositionAcrossFeeds() {
        val selected = ArchiveDashSegmentSelector.selectAligned(
            candidateWindows = listOf(
                listOf(candidate(10, 0), candidate(11, 1_000_000), candidate(12, 2_000_000)),
                listOf(candidate(30, 40_000), candidate(31, 1_040_000), candidate(32, 2_040_000))
            ),
            targetTimeUs = 1_100_000,
            previousStartUs = null,
            toleranceUs = 100_000
        )

        assertEquals(listOf(11L, 31L), selected?.map { it.number })
    }

    @Test
    fun choosesOnlyTheNextContiguousSegmentAfterTheLastCapturedSegment() {
        val selected = ArchiveDashSegmentSelector.selectAligned(
            candidateWindows = listOf(
                listOf(candidate(10, 0), candidate(11, 1_000_000), candidate(12, 2_000_000)),
                listOf(candidate(30, 30_000), candidate(31, 1_030_000), candidate(32, 2_030_000))
            ),
            targetTimeUs = 1_100_000,
            previousStartUs = 0,
            toleranceUs = 100_000
        )

        assertEquals(listOf(11L, 31L), selected?.map { it.number })
    }

    @Test
    fun waitsInsteadOfCapturingFarAheadOfTheArchivePlayer() {
        val selected = ArchiveDashSegmentSelector.selectAligned(
            candidateWindows = listOf(
                listOf(candidate(10, 0), candidate(11, 2_000_000)),
                listOf(candidate(20, 20_000), candidate(21, 2_020_000))
            ),
            targetTimeUs = 500_000,
            previousStartUs = 0,
            toleranceUs = 100_000,
            maximumLeadUs = 750_000
        )

        assertNull(selected)
    }

    @Test
    fun refusesFeedsWithoutACommonTimestampWithinTolerance() {
        val selected = ArchiveDashSegmentSelector.selectAligned(
            candidateWindows = listOf(
                listOf(candidate(10, 0), candidate(11, 1_000_000)),
                listOf(candidate(20, 300_000), candidate(21, 1_300_000))
            ),
            targetTimeUs = 0,
            previousStartUs = null,
            toleranceUs = 100_000
        )

        assertNull(selected)
    }

    @Test
    fun continuingCaptureNeverSkipsAnUnmatchedFragmentToReachALaterMatch() {
        val first = listOf(candidate(10, 0), candidate(11, 1_000_000), candidate(12, 2_000_000))
        val second = listOf(candidate(20, 0), candidate(22, 2_000_000))
        assertNull(ArchiveDashSegmentSelector.selectAligned(
            listOf(first, second), targetTimeUs = 2_000_000,
            previousStartUs = 0, toleranceUs = 100_000, maximumLeadUs = 2_000_000
        ))
    }

    @Test
    fun initialArchiveSelectionMayUseAnOlderCompleteWindow() {
        val first = listOf(candidate(10, 0), candidate(11, 1_000_000), candidate(12, 2_000_000))
        val second = listOf(candidate(20, 0), candidate(22, 2_000_000))
        val result = ArchiveDashSegmentSelector.selectAligned(
            listOf(first, second), targetTimeUs = 1_100_000,
            previousStartUs = null, toleranceUs = 100_000
        )
        assertEquals(listOf(10L, 20L), result?.map { it.number })
    }

    @Test
    fun continuingSelectionUsesChronologicallyNextCandidateEvenWhenListIsUnsorted() {
        val first = listOf(candidate(13, 3_000_000), candidate(11, 1_000_000),
            candidate(12, 2_000_000), candidate(10, 0))
        val second = listOf(candidate(23, 3_000_000), candidate(21, 1_000_000),
            candidate(22, 2_000_000), candidate(20, 0))
        val picked = ArchiveDashSegmentSelector.selectAligned(
            listOf(first, second), targetTimeUs = 1_100_000, previousStartUs = 0,
            toleranceUs = 10, maximumLeadUs = 2_000_000
        )
        assertEquals(listOf(11L, 21L), picked?.map { it.number })
    }

    @Test
    fun continuationCannotSkipUnmatchedNextCandidateEvenIfLaterOneMatches() {
        val first = listOf(candidate(13, 3_000_000), candidate(11, 1_000_000),
            candidate(12, 2_000_000), candidate(10, 0))
        val second = listOf(candidate(23, 3_000_000), candidate(22, 2_000_000),
            candidate(20, 0))
        assertNull(ArchiveDashSegmentSelector.selectAligned(
            listOf(first, second), targetTimeUs = 2_000_000, previousStartUs = 0,
            toleranceUs = 10, maximumLeadUs = 2_000_000
        ))
    }

    @Test fun indexedMatchesReferenceWithDuplicatesGapsAndUnsortedFallback() {
        val starts=listOf(longArrayOf(0,1_000,1_000,3_000,4_000),longArrayOf(0,1_030,3_010,4_060))
        val cases=listOf(starts, listOf(starts[0].reversedArray(),starts[1]))
        for(case in cases) {
            val indexed=case.mapIndexed{i,values->ArchiveDashSegmentSelector.IndexedWindow(values,i*10L)}
            val reference=indexed.map{it.asCandidates()}
            for(target in -10L..5000L step 113L) {
                for(previous in listOf(null,0L,1000L,3000L)) {
                    val expected=ArchiveDashSegmentSelector.selectAligned(reference,target,previous,100,2000)
                    assertEquals(expected,ArchiveDashSegmentSelector.selectIndexed(indexed,target,previous,100,2000))
                }
            }
        }
    }

    @Test fun extremeSignedTimestampsNeverAppearWithinOrdinaryTolerance() {
        val window=listOf(listOf(candidate(1,Long.MIN_VALUE)),listOf(candidate(2,Long.MAX_VALUE)))
        assertNull(ArchiveDashSegmentSelector.selectAligned(window,Long.MIN_VALUE,null,1_000))
        val indexed=window.map{ArchiveDashSegmentSelector.IndexedWindow(it.map{c->c.absoluteStartUs}.toLongArray())}
        assertNull(ArchiveDashSegmentSelector.selectIndexed(indexed,Long.MIN_VALUE,null,1_000))
        assertNull(ArchiveDashSegmentSelector.selectAligned(window,Long.MAX_VALUE,0,1_000))
        assertNull(ArchiveDashSegmentSelector.selectIndexed(indexed,Long.MAX_VALUE,0,1_000))
    }

    @Test fun malformedAdjustedStartCannotFallBackAsUnorderedTimeline() {
        val overflow=ArchiveDashSegmentSelector.IndexedWindow(longArrayOf(Long.MAX_VALUE,0),1)
        val peer=ArchiveDashSegmentSelector.IndexedWindow(longArrayOf(Long.MIN_VALUE))
        assertNull(ArchiveDashSegmentSelector.selectIndexed(listOf(overflow,peer),Long.MIN_VALUE,null,0))
        val underflow=ArchiveDashSegmentSelector.IndexedWindow(longArrayOf(Long.MIN_VALUE),-1)
        val last=ArchiveDashSegmentSelector.IndexedWindow(longArrayOf(Long.MAX_VALUE))
        assertNull(ArchiveDashSegmentSelector.selectIndexed(listOf(underflow,last),Long.MAX_VALUE,null,0))
    }

    private fun candidate(number: Long, absoluteStartUs: Long) =
        ArchiveDashSegmentSelector.Candidate(number, absoluteStartUs)
}

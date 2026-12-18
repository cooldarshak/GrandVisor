package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class HevcArchiveAtlasPlanTest {
    @Test fun sharedUniformLayoutPreservesEverySourceAndRasterFillerMapping() {
        val plan = HevcArchiveAtlasPlan(2,2)
        val cells = HevcUniformArchiveLayout.cells(plan,3,2,2)
        assertEquals(16,cells.size)
        for (slot in 0..3) for (tile in 0..3) {
            val cell = cells[slot*4+tile]
            assertEquals(minOf(slot,2),cell.feedIndex)
            assertEquals(tile,cell.sourceTileIndex)
            assertEquals((slot%2)*2+tile%2,cell.outputColumn)
            assertEquals((slot/2)*2+tile/2,cell.outputRow)
        }
        assertEquals(16,cells.map { it.outputColumn to it.outputRow }.toSet().size)
    }

    @Test fun areaEvidenceDoesNotTreatFeasibleUniformPlanAsMinimum() {
        val legacy = HevcArchiveAtlasPlan.choose(3, 960, 544, 1920, 1632)!!
        assertEquals(HevcArchiveAtlasPlan(2, 2), legacy)
        val unique = 3L * 960 * 544
        assertEquals(HevcAtlasAreaEvidence.UNVERIFIED,
            HevcAtlasAreaEvidence.classify(legacy.columns * legacy.rows * 960L * 544, unique, false))
        assertEquals(HevcAtlasAreaEvidence.SOURCE_LOWER_BOUND,
            HevcAtlasAreaEvidence.classify(unique, unique, false))
        assertEquals(HevcAtlasAreaEvidence.BOUNDED_MIXED_DOMAIN,
            HevcAtlasAreaEvidence.classify(unique + 1, unique, true))
        assertEquals(HevcAtlasAreaEvidence.INVALID_AREA,
            HevcAtlasAreaEvidence.classify(unique - 1, unique, true))
    }

    @Test fun keepsExistingRowWhenItFits() {
        assertEquals(HevcArchiveAtlasPlan(4, 1), HevcArchiveAtlasPlan.choose(4, 960, 544, 4096, 2160))
    }

    @Test fun largerSelectionsCanUseRowsInsteadOfAnOverwidePicture() {
        val atlas = HevcArchiveAtlasPlan.choose(24, 480, 272, 4096, 2160)!!
        assertTrue(atlas.rows > 1)
        assertTrue(atlas.columns * atlas.rows >= 24)
        assertTrue(atlas.columns * 480 <= 4096)
        assertTrue(atlas.rows * 272 <= 2160)
        assertEquals(24, atlas.columns * atlas.rows)
    }

    @Test fun sevenAndEightSourcesRequireOneConformingCodedAtlas() {
        val seven = HevcArchiveAtlasPlan.choose(7, 480, 272, 4096, 2160)!!
        val eight = HevcArchiveAtlasPlan.choose(8, 480, 272, 4096, 2160)!!
        assertTrue(seven.columns * seven.rows >= 7)
        assertTrue(eight.columns * eight.rows >= 8)
        assertTrue(seven.columns * 480 <= 4096 && seven.rows * 272 <= 2160)
        assertTrue(eight.columns * 480 <= 4096 && eight.rows * 272 <= 2160)
        assertNull(HevcArchiveAtlasPlan.choose(8, 1920, 1088, 4096, 2160))
    }

    @Test fun rejectsASelectionThatCannotFitAnyRowsOrColumns() {
        assertNull(HevcArchiveAtlasPlan.choose(24, 1920, 1088, 4096, 2160))
    }

    @Test fun expandsTheReservationWithoutChangingSourceQuality() {
        assertEquals(4, HevcArchiveAtlasPlan.expandedReservation(1920, 1088, 64, 4, 4096) { w, h ->
            w == 3840 && h == 2176
        })
        assertEquals(8, HevcArchiveAtlasPlan.expandedReservation(960, 576, 64, 4, 4096) { _, _ -> true })
        assertEquals(4, HevcArchiveAtlasPlan.expandedReservation(960, 576, 64, 4, 4096) { _, h -> h == 576 })
        assertEquals(4, HevcArchiveAtlasPlan.expandedReservation(960, 576, 64, 64, 4096) { _, _ -> true })
        assertNull(HevcArchiveAtlasPlan.expandedReservation(1920, 1080, 64, 4, 4096) { _, _ -> true })
        assertNull(HevcArchiveAtlasPlan.expandedReservation(960, 576, 64, 4, 4096) { _, _ -> false })
    }
}

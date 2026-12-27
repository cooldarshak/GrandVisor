package app.grandvisor.tiled

import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Real parsed SPS/PPS fixture metadata: this never modifies encrypted sample bytes. */
class HevcMixedArchiveAtlasPlanTest {
    private fun source(name: String = "feed_a.hevc"): HevcMixedArchiveAtlasPlan.Source {
        val directory = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")?.let(::File)
        assumeTrue("Independent HEVC fixture directory missing", directory?.isDirectory == true)
        val stream = File(directory!!, name)
        assertTrue("Independent HEVC fixture missing: $name", stream.isFile)
        val nals = HevcBitstream.splitAnnexB(stream.readBytes())
        val vps = HevcParameterSets.parseVps(nals.first { it.type == 32 }.bytes)
        val sps = HevcParameterSets.parseSps(nals.first { it.type == 33 }.bytes)
        val pps = HevcParameterSets.parsePps(nals.first { it.type == 34 }.bytes, sps)
        return HevcMixedArchiveAtlasPlan.Source(vps, sps, pps)
    }

    @Test fun exactUniformCandidateUsesValidatedSourceGridAndMandatoryAdmission() {
        val src = source("feed_aligned.hevc")
        // A dedicated aligned source makes this admission test mandatory in fixture CI.
        assertTrue(src.sps.width % src.sps.ctbSize == 0 && src.sps.height % src.sps.ctbSize == 0)
        val sources = List(3) { src }
        val w = src.sps.width
        val h = src.sps.height
        var calls = 0
        assertNull(HevcUniformArchiveLayout.candidate(sources,2*w,3*h) { calls++; false })
        assertTrue(calls > 0)
        val candidate = HevcUniformArchiveLayout.candidate(sources,2*w,3*h) { true }!!
        assertEquals(HevcArchiveAtlasPlan(1,3),candidate.atlas)
        assertEquals(w,candidate.geometry.codedWidth)
        assertEquals(3*h,candidate.geometry.codedHeight)
        assertEquals(setOf(0,1,2),candidate.cells.map { it.feedIndex }.toSet())
        assertNull(HevcUniformArchiveLayout.candidate(listOf(src,src,
            src.copy(sps=src.sps.copy(width=src.sps.width+1))),2*w,3*h) { error("mismatch must reject before admission") })
    }

    @Test fun staleSelectionCancelsBeforeReturningAnyAtlasPlan() {
        val sample = source()
        var checks = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            HevcMixedArchiveAtlasPlan.choose(List(5) { sample }, checkCancelled = {
                if (++checks >= 2) throw kotlinx.coroutines.CancellationException("obsolete")
            })
        }
        assertEquals(2, checks)
    }

    @Test fun equalSourcesHaveExactlyTwoCodedPicturesAndOneSourceRectPerFeed() {
        val sample = source()
        val selected = HevcMixedArchiveAtlasPlan.choose(listOf(sample, sample),
            maximumWidth = 4096, maximumHeight = 2176)
        assertNotNull(selected)
        val atlas = selected!!
        assertEquals(2L * sample.sps.width * sample.sps.height,
            atlas.codedWidth.toLong() * atlas.codedHeight)
        assertEquals(2, atlas.sourceRects.size)
        assertEquals(2, atlas.cells.size)
        assertTrue(atlas.smallestAreaProven)
        assertEquals(0, atlas.rejectedDecoderCapabilities)
        assertFalse(atlas.searchBudgetLimited)
    }

    @Test fun allDeviceRejectedCandidatesFailClosedRatherThanSwitchingDecoders() {
        val source = source()
        val rejected = HevcMixedArchiveAtlasPlan.choose(listOf(source, source),
            outputEligible = { _, _ -> false })
        assertNull(rejected)
    }

    @Test fun tenCompatibleClearSourcesReachGeometryAndDecoderAdmission() {
        val sample = source("feed_aligned.hevc")
        val width = sample.sps.width * 5
        val height = sample.sps.height * 2
        val sources = List(10) { sample }
        var checked = false
        val atlas = requireNotNull(HevcMixedArchiveAtlasPlan.choose(sources, width, height,
            outputEligible = { w, h -> checked = true; w <= width && h <= height }))
        assertTrue(checked)
        assertEquals(sources.indices.toSet(), atlas.cells.map { it.feedIndex }.toSet())
        assertEquals(10, atlas.sourceRects.size)
        assertNull(HevcMixedArchiveAtlasPlan.choose(sources, width, height, outputEligible = { _, _ -> false }))
        assertNull(HevcMixedArchiveAtlasPlan.choose(sources + sample, width, height))
    }

    @Test fun knownRatesOnlyChangeFillerSourcesInAnAlreadyLegalAtlas() {
        val sample = source("feed_aligned.hevc")
        val width = sample.sps.width * 3
        val height = sample.sps.height * 2
        val sources = List(5) { i -> sample.copy(advertisedAverageBitrate = if (i == 4) 10_000 else 20_000) }
        val ranked = requireNotNull(HevcMixedArchiveAtlasPlan.choose(sources, width, height))
        val baseline = requireNotNull(HevcMixedArchiveAtlasPlan.choose(
            sources.map { it.copy(advertisedAverageBitrate = null) }, width, height))
        assertEquals(baseline.grid, ranked.grid)
        assertEquals(baseline.sourceRects, ranked.sourceRects)
        assertEquals(baseline.fillerSlots, ranked.fillerSlots)
        val filler = ranked.fillerSlots.single()
        assertEquals(0, baseline.cells[filler].feedIndex)
        assertEquals(4, ranked.cells[filler].feedIndex)
        assertEquals(baseline.cells.filterIndexed { i, _ -> i != filler },
            ranked.cells.filterIndexed { i, _ -> i != filler })
    }

    @Test fun differentSourceWidthCannotInventATileOrExceedBoundaries() {
        val first = source()
        val ctb = first.sps.ctbSize
        val secondWidthCtbs = (first.sps.picWidthInCtbs / 2).coerceAtLeast(1)
        val secondWidth = secondWidthCtbs * ctb
        assumeTrue("Fixture must offer room for a smaller compatible tile",
            secondWidth < first.sps.width)
        val sps = first.sps.copy(width = secondWidth, displayWidth = secondWidth,
            picWidthInCtbs = secondWidthCtbs, conformanceWindowRight = 0)
        val pps = first.pps.copy(numTileColumns = 1, numTileRows = 1,
            tileColumnWidthsInCtbs = listOf(secondWidthCtbs),
            tileRowHeightsInCtbs = listOf(sps.picHeightInCtbs),
            explicitColumnWidthsMinus1 = emptyList(), explicitRowHeightsMinus1 = emptyList())
        val second = HevcMixedArchiveAtlasPlan.Source(first.vps, sps, pps)
        val atlas = HevcMixedArchiveAtlasPlan.choose(listOf(first, second),
            maximumWidth = 4096, maximumHeight = 2176)
        assertNotNull("Compatible uneven source geometry must find a real bounded atlas", atlas)
        if (atlas != null) {
            assertEquals(2, atlas.sourceRects.size)
            assertEquals(secondWidth, atlas.sourceRects[1].width)
            assertTrue(atlas.codedWidth <= 4096 && atlas.codedHeight <= 2176)
            assertTrue(atlas.codedWidth.toLong() * atlas.codedHeight >=
                first.sps.width.toLong() * first.sps.height +
                secondWidth.toLong() * second.sps.height)
            assertTrue(atlas.cells.map { it.feedIndex }.containsAll(listOf(0, 1)))
            assertTrue(atlas.smallestAreaProven || atlas.searchBudgetLimited)
        }
        // A size that cannot contain even the first source must always reject.
        assertNull(HevcMixedArchiveAtlasPlan.choose(listOf(first, second),
            maximumWidth = ctb, maximumHeight = ctb))
    }

    @Test fun nonZeroConformanceOriginUsesChromaCropUnits() {
        val first = source()
        val sps = first.sps
        assertEquals(1, sps.chromaFormatIdc)
        assertFalse(sps.separateColourPlane)
        val cropped = sps.copy(conformanceWindowLeft = sps.conformanceWindowLeft + 2,
            conformanceWindowTop = sps.conformanceWindowTop + 1,
            displayWidth = sps.displayWidth - 4, displayHeight = sps.displayHeight - 2)
        val rect = HevcMixedArchiveAtlasPlan.visibleRect(1920, 1088, cropped)
        assertEquals(1920 + 2 * cropped.conformanceWindowLeft, rect.x)
        assertEquals(1088 + 2 * cropped.conformanceWindowTop, rect.y)
        assertEquals(cropped.displayWidth, rect.width)
        assertEquals(cropped.displayHeight, rect.height)
    }

    @Test fun invalidOrOverflowingBoundsAreRejectedWithoutThrowing() {
        val first = source()
        assertNull(HevcMixedArchiveAtlasPlan.choose(listOf(first, first), maximumWidth = 0))
        assertNull(HevcMixedArchiveAtlasPlan.choose(listOf(first, first), maximumHeight = 0))
        assertNull(HevcMixedArchiveAtlasPlan.choose(emptyList()))
    }
    @Test fun previewRequiresRealCodedGeometryAndMatchingTiming() {
        assertEquals(listOf(270,360), OnboardPreview.candidates(540,listOf(360,270,270,540)))
        assertEquals(emptyList<Int>(), OnboardPreview.candidates(270,listOf(270)))
        val base = source("feed_aligned.hevc")
        fun check(src: HevcMixedArchiveAtlasPlan.Source, rate: Double) =
            OnboardPreview.preflight(listOf(base),src,270,rate,50.0,{_,_->true},{true})
        assertEquals("DISPLAY",check(base,50.0))
        val advertised = base.copy(sps=base.sps.copy(displayWidth=480,displayHeight=270))
        assertEquals("RATE",check(advertised,30.0))
        assertEquals("FORMAT",check(advertised.copy(sps=advertised.sps.copy(bitDepthLuma=12)),50.0))
    }
}

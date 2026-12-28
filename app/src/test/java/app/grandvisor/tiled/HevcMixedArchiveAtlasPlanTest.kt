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

    @Test fun fullProgrammeWithOneToNineSmallOnboardsFitsObservedTilePartitions() {
        // Replay the logged 3x3 and 1x1 coded grids and chroma crops with
        // compatible fixture coding tools. This is geometry evidence only.
        val seed = source("feed_aligned.hevc")
        fun picture(n: Int, visibleWidth: Int, visibleHeight: Int, cellW: Int = 640, cellH: Int = 384): HevcMixedArchiveAtlasPlan.Source {
            val ctb = 32
            val sps = seed.sps.copy(width=n*cellW,height=n*cellH,ctbSize=ctb,log2CtbSize=5,
                picWidthInCtbs=n*cellW/ctb,picHeightInCtbs=n*cellH/ctb,
                conformanceWindowLeft=0,conformanceWindowTop=0,
                conformanceWindowRight=(n*cellW-visibleWidth)/2,conformanceWindowBottom=(n*cellH-visibleHeight)/2,
                displayWidth=visibleWidth,displayHeight=visibleHeight)
            val pps = seed.pps.copy(tilesEnabled=true,uniformTileSpacing=true,loopFilterAcrossTiles=false,numTileColumns=n,numTileRows=n,
                tileColumnWidthsInCtbs=List(n) { cellW/ctb },tileRowHeightsInCtbs=List(n) { cellH/ctb },
                explicitColumnWidthsMinus1=emptyList(),explicitRowHeightsMinus1=emptyList())
            return seed.copy(sps=sps,pps=pps)
        }
        val programme = picture(3,1920,1080)
        val onboard = picture(1,480,270)
        assertNull(HevcMixedArchiveAtlasPlan.choose(List(4) { programme }))
        val medium = picture(2,960,540)
        // #168. Five and six sources require room for repeat cells.
        // The ten-source case has small cameras before four larger ones.
        for (set in listOf(
            listOf(programme, medium, medium, onboard, medium),
            listOf(programme, medium, medium, onboard, onboard, medium),
            listOf(medium,onboard,medium,onboard,onboard,onboard,medium,medium,medium,medium),
        )) {
            val plan = requireNotNull(HevcMixedArchiveAtlasPlan.choose(set))
            assertEquals(if (set.size < 7) 25 else 30, plan.cells.size)
            assertEquals(set.map { it.sps.displayHeight }, plan.sourceRects.map { it.height })
            assertEquals(set.indices.toSet(), plan.cells.map { it.feedIndex }.toSet())
            assertFalse(plan.searchBudgetLimited)
            assertTrue(plan.codedWidth <= 4096 && plan.codedHeight <= 2176)
            assertNull(HevcMixedArchiveAtlasPlan.choose(set, outputEligible = { _,_ -> false }))
        }
        for (count in 1..9) {
            val sources = listOf(programme) + List(count) { onboard }
            val result = requireNotNull(HevcMixedArchiveAtlasPlan.choose(sources)) { "Missing layout for $count cameras" }
            assertEquals(sources.indices.toSet(),result.cells.map { it.feedIndex }.toSet())
            assertEquals(1920,result.sourceRects.first().width)
            assertTrue(result.sourceRects.drop(1).all { it.width==480 && it.height==270 })
        }

        // Real SPS geometry from the two build 162 recordings. Both
        // variants have 480x270 visible pixels but very different padding.
        fun sweep(main: HevcMixedArchiveAtlasPlan.Source, camera: HevcMixedArchiveAtlasPlan.Source,
                  expected: Int) {
            for (count in 1..24) {
                val inputs = listOf(main) + List(count) { camera }
                val plan = HevcMixedArchiveAtlasPlan.choose(inputs,gridTrial=true)
                if (count > expected) {
                    assertNull("over budget at $count",plan)
                    continue
                }
                val fit = requireNotNull(plan) { "no geometry at $count" }
                assertEquals(inputs.indices.toSet(),fit.cells.map { it.feedIndex }.toSet())
                assertEquals(inputs.size,fit.sourceRects.toSet().size)
                assertTrue(fit.sourceRects.drop(1).all { it.width == 480 && it.height == 270 })
                assertTrue(fit.codedWidth <= 4096 && fit.codedHeight <= 2176)
                assertTrue(fit.searchNodes <= 64)
                assertFalse(fit.searchBudgetLimited)
                assertNull(HevcMixedArchiveAtlasPlan.choose(inputs,gridTrial=true,outputEligible={ _,_->false }))
                if (count==10) assertNull(HevcMixedArchiveAtlasPlan.choose(inputs))
            }
        }
        sweep(programme,onboard,21)
        sweep(picture(2,1920,1080,960,544),picture(1,480,270,960,544),12)
        sweep(picture(2,1280,720),onboard,23)
        assertNull(HevcMixedArchiveAtlasPlan.choose(listOf(programme) + List(10){ picture(1,640,360) },gridTrial=true))
    }
}

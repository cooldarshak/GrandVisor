package app.grandvisor.tiled

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class HevcClearCmafGridComposerTest {
    @Test
    fun sizesBoundedAnnexBSamplesWithoutCopyingWholeFragments() {
        val twoBytePrefixes = byteArrayOf(77, 0, 3, 11, 22, 33, 0, 2, 44, 55, 88)
        assertEquals(13, HevcClearCmafGridComposer.annexBSizeForSample(
            twoBytePrefixes, offset = 1, sampleLength = 9, lengthSize = 2))
        assertEquals(13, HevcClearCmafGridComposer.annexBSizeForSample(
            byteArrayOf(2, 11, 12, 3, 13, 14, 15), 0, 7, 1))
        assertEquals(6, HevcClearCmafGridComposer.annexBSizeForSample(
            byteArrayOf(0, 0, 2, 9, 10), 0, 5, 3))
        assertEquals(6, HevcClearCmafGridComposer.annexBSizeForSample(
            byteArrayOf(0, 0, 0, 2, 9, 10), 0, 6, 4))
    }

    @Test
    fun rejectsMalformedLengthPrefixesAndOutOfBoundsSamples() {
        fun invalid(bytes: ByteArray, offset: Int, length: Int, prefix: Int) =
            runCatching { HevcClearCmafGridComposer.annexBSizeForSample(bytes, offset, length, prefix) }.isFailure
        assertTrue(invalid(byteArrayOf(0, 4, 9, 10), 0, 4, 2))
        assertTrue(invalid(byteArrayOf(0), 0, 1, 2))
        assertTrue(invalid(byteArrayOf(0, 2, 9, 10), 2, 3, 2))
        assertTrue(invalid(byteArrayOf(0, 2, 9, 10), 0, 4, 5))
    }

    @Test
    fun composesTwoTimedClearCmafFeedsIntoOneGridTrack() {
        val fixtureDir = System.getenv("GRANDVISOR_HEVC_FIXTURE_DIR")
            ?.takeIf { it.isNotBlank() }?.let(::File)
        assumeTrue("Independent HEVC source fixtures are not configured", fixtureDir != null)

        val feeds = listOf("feed_a.hevc", "feed_b.hevc").mapIndexed { index, name ->
            fixtureFeed(File(fixtureDir!!, name), index, 25)
        }

        // Exercise the real independently encoded source, not a fake parser.
        // No temporary source NAL arrays are needed when the picture is unchanged.
        val original = feeds.first()
        val originalInit = original.initializationSegment.copyOf()
        val originalMedia = original.mediaFragments.map { it.copyOf() }
        val passthrough = HevcClearCmafGridComposer.passThrough(original)
        assertEquals(50, passthrough.sampleCount)
        assertTrue(passthrough.sourceNalCopyBytesAvoided > 0L)
        assertTrue(passthrough.initializationSegment !== original.initializationSegment)
        assertTrue(passthrough.initializationSegment.contentEquals(originalInit))
        passthrough.mediaFragments.zip(originalMedia).forEachIndexed { index, (actual, expected) ->
            assertTrue(actual !== original.mediaFragments[index])
            assertTrue(actual.contentEquals(expected))
            actual.fill(0)
            assertTrue(original.mediaFragments[index].contentEquals(expected))
        }
        passthrough.initializationSegment.fill(0)
        assertTrue(original.initializationSegment.contentEquals(originalInit))

        val output = HevcClearCmafGridComposer.compose(
            HevcClearCmafGridComposer.Request(
                feeds = feeds,
                outputGrid = HevcOutputGridDimensions(columns = 2, rows = 1),
                cells = listOf(
                    HevcTizenGridComposer.CellSelection(0, 0, 0, 0),
                    HevcTizenGridComposer.CellSelection(1, 0, 1, 0)
                ),
                outputTrackId = 9,
                frameRateNumerator = 25
            ), reuseValidatedHeaders = false
        )

        assertEquals(1920, output.codedWidth)
        assertEquals(544, output.codedHeight)
        assertEquals(1920, output.displayWidth)
        assertEquals(540, output.displayHeight)
        assertEquals(50, output.sampleCount)
        assertEquals(2, output.fragmentCount)
        assertEquals(100, output.evidence.size)
        assertTrue("Multifeed must avoid materializing source VCL NALs", output.sourceNalCopyBytesAvoided > 0L)
        assertTrue("Final CMAF writer must avoid standalone rewritten CABAC tails", output.rewrittenTailStagingBytesAvoided > 0L)
        assertTrue(original.initializationSegment.contentEquals(originalInit))
        original.mediaFragments.zip(originalMedia).forEach { (actual, expected) ->
            assertTrue("Borrowed source media must remain unchanged", actual.contentEquals(expected))
        }
        // CPU counters are thread-local; the fixture still proves these fields
        // are populated without affecting deterministic pixel or CMAF comparisons.
        assertTrue(output.parseCpuMs >= 0)
        assertTrue(output.rewriteCpuMs >= 0)
        assertTrue(output.packageCpuMs >= 0)
        assertTrue(output.cmafInspectorMs >= 0)
        assertTrue(output.nalInspectorMs >= 0)
        if (!System.getenv("PITWALL_G0_SLICE_DIR").isNullOrBlank()) {
            println("G0 JVM real two-feed grid sampleCount=${output.sampleCount} " +
                "parseCpuMs=${output.parseCpuMs} rewriteCpuMs=${output.rewriteCpuMs} " +
                "packageCpuMs=${output.packageCpuMs} cmafInspectorMs=${output.cmafInspectorMs} " +
                "nalInspectorMs=${output.nalInspectorMs} sourceCopyAvoided=${output.sourceNalCopyBytesAvoided} " +
                "rewrittenTailStagingAvoided=${output.rewrittenTailStagingBytesAvoided}")
        }

        // A session validates each exact rendition's init once. Reusing that immutable
        // metadata must not change a single output byte or weaken fragment checks.
        val cachedOutput = HevcClearCmafGridComposer.compose(
            HevcClearCmafGridComposer.Request(
                feeds = feeds.map { feed ->
                    val init = CmafBoxInspector.inspect(feed.initializationSegment)
                    val inspected = feed.mediaFragments.map { HevcClearCmafGridComposer.InspectedMedia.inspect(it, init) }
                    assertTrue(runCatching { inspected.first().reportFor(feed.mediaFragments.first().copyOf(), init) }.isFailure)
                    assertTrue(runCatching { inspected.first().reportFor(feed.mediaFragments.first(),
                        CmafBoxInspector.inspect(feed.initializationSegment)) }.isFailure)
                    feed.copy(validatedInitialization = init, inspectedMedia = inspected)
                },
                outputGrid = HevcOutputGridDimensions(columns = 2, rows = 1),
                cells = listOf(
                    HevcTizenGridComposer.CellSelection(0, 0, 0, 0),
                    HevcTizenGridComposer.CellSelection(1, 0, 1, 0)
                ),
                outputTrackId = 9,
                frameRateNumerator = 25
            )
        )
        assertEquals(0, output.reusedSourceHeaders)
        assertTrue("fixture must exercise exact source-header reuse", cachedOutput.reusedSourceHeaders > 0)
        assertTrue(output.initializationSegment.contentEquals(cachedOutput.initializationSegment))
        output.mediaFragments.zip(cachedOutput.mediaFragments).forEach { (actual, cached) ->
            assertTrue(actual.contentEquals(cached))
        }

        // Independently prepare each exact feed, then compose in source order.
        val prepared=feeds.mapIndexed{index,feed->
            HevcClearCmafGridComposer.prepareFeed(feed,index)
        }
        val preparedRequest=HevcClearCmafGridComposer.Request(
            feeds=feeds,outputGrid=HevcOutputGridDimensions(2,1),
            cells=listOf(HevcTizenGridComposer.CellSelection(0,0,0,0),
                HevcTizenGridComposer.CellSelection(1,0,1,0)),outputTrackId=9,frameRateNumerator=25)
        val fullCanvas = HevcClearCmafGridComposer.compose(preparedRequest.copy(fullCodedCanvas = true))
        assertEquals(output.codedWidth, fullCanvas.displayWidth)
        assertEquals(output.codedHeight, fullCanvas.displayHeight)
        assertTrue(output.mediaFragments.zip(fullCanvas.mediaFragments).all { (original, normalized) ->
            original.contentEquals(normalized)
        })
        val fullTrack = CmafBoxInspector.inspect(fullCanvas.initializationSegment).tracks.single()
        assertEquals(output.codedHeight, fullTrack.height)
        assertEquals(output.codedHeight, fullTrack.hevcConfiguration?.sps?.single()?.displayHeight)
        System.getenv("PITWALL_GB_CMAF_INPUT_DIR")?.let { path ->
            exportFixture(File(path, "full-canvas"), feeds, fullCanvas)
        }
        try{
            assertTrue(prepared[0].take(feeds[0].copy(mediaFragments=feeds[0].mediaFragments.map{it.copyOf()}),0)==null)
            assertTrue(prepared[0].take(feeds[0],1)==null)
            val pipelined=HevcClearCmafGridComposer.compose(preparedRequest,preparedFeeds=prepared)
            try{
                assertTrue(output.initializationSegment.contentEquals(pipelined.initializationSegment))
                assertTrue(output.mediaFragments.zip(pipelined.mediaFragments).all{(left,right)->left.contentEquals(right)})
                assertTrue(prepared[0].take(feeds[0],0)==null)
            }finally{pipelined.initializationSegment.fill(0);pipelined.mediaFragments.forEach{it.fill(0)}}
        }finally{prepared.forEach{it.close()}}

        System.getenv("PITWALL_GB_CMAF_INPUT_DIR")?.let { path ->
            exportFixture(File(path), feeds, output)
        }

        val composedBytes = output.mediaFragments.fold(output.initializationSegment) { acc, fragment ->
            acc + fragment
        }
        val report = CmafBoxInspector.inspect(composedBytes)
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertEquals(1, report.tracks.size)
        assertEquals(9L, report.tracks.single().trackId)
        assertEquals("hvc1", report.tracks.single().sampleEntry)
        assertFalse(report.tracks.single().encrypted)
        assertEquals(2, report.fragments.size)
        assertEquals(listOf(0L, 90_000L), report.fragments.map { it.baseDecodeTimeTicks })
        assertEquals(listOf(25, 25), report.fragments.map { it.sampleCount })
        assertEquals(listOf(90_000L, 90_000L), report.fragments.map { it.totalDurationTicks })
        assertTrue(report.fragments.all { it.timingComplete })

        val dashPackage = HevcComposedDashPackageBuilder.build(
            output.initializationSegment,
            output.mediaFragments
        )
        assertEquals(1920, dashPackage.width)
        assertEquals(540, dashPackage.height)
        assertEquals(50, dashPackage.sampleCount)
        assertEquals(output.fragmentCount, dashPackage.fragmentCount)
        assertEquals(4, dashPackage.resources.size)
        assertEquals(1, Regex("<Representation ").findAll(dashPackage.manifest).count())
        assertEquals(2, Regex("<SegmentURL ").findAll(dashPackage.manifest).count())
        assertTrue(dashPackage.resources.containsKey("segment-0.m4s"))
        assertTrue(dashPackage.resources.containsKey("segment-1.m4s"))
        assertTrue(dashPackage.manifest.contains("codecs=\"hvc1\""))
        assertTrue("MPD duration must be valid ISO-8601 seconds",
            dashPackage.manifest.contains("mediaPresentationDuration=\"PT2S\""))
        assertTrue("Period duration must be valid ISO-8601 seconds",
            dashPackage.manifest.contains("duration=\"PT2S\""))
        assertTrue(dashPackage.manifest.contains("sourceURL=\"init.mp4\""))
        assertFalse("Clear output must not advertise DRM protection", dashPackage.manifest.contains("ContentProtection"))

        val evidenceDirectory = System.getenv("GRANDVISOR_HEVC_OUTPUT_PARAMETER_DIR")
            ?.takeIf { it.isNotBlank() }?.let(::File)
        assumeTrue("CI evidence directory is not configured", evidenceDirectory != null)
        assertTrue(evidenceDirectory!!.mkdirs() || evidenceDirectory.isDirectory)
        File(evidenceDirectory, "hevc_tizen_cmaf_grid.mpd").writeText(dashPackage.manifest)
        File(evidenceDirectory, "hevc_tizen_cmaf_grid.mp4").writeBytes(composedBytes)
    }

    @Test
    fun exportsTwoFullTiledFeedsForRustDifferential() {
        val directory = System.getenv("PITWALL_GB_CMAF_INPUT_DIR")?.let(::File) ?: return
        val tileDir = File(requireNotNull(System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")))
        val grid = HevcOutputGridDimensions(columns = 4, rows = 2)
        val cells = (0 until 8).map { output ->
            val (column, row) = (output % 4) to (output / 4)
            HevcTizenGridComposer.CellSelection(column / 2, row * 2 + column % 2, column, row)
        }
        val fixtureCases = listOf(
            Triple("tiled", "source_vod_alt_tiled_2x2.hevc", 512),
            Triple("mixed", "source_vod_mixed_tiled_2x2.hevc", 640),
        )
        fixtureCases.forEach { (name, secondSource, width) ->
            val sources = listOf("source_vod_tiled_2x2.hevc", secondSource)
            val feeds = sources.mapIndexed { index, source -> fixtureFeed(File(tileDir, source), index, 50) }
            val result = HevcClearCmafGridComposer.compose(
                HevcClearCmafGridComposer.Request(feeds, grid, cells, outputTrackId = 9, frameRateNumerator = 25)
            )
            assertEquals(50, result.sampleCount)
            assertEquals(width, result.displayWidth)
            assertEquals(128, result.displayHeight)
            assertEquals(400, result.evidence.size)
            exportFixture(File(directory, name), feeds, result)
        }
    }

    private fun fixtureFeed(
        input: File, index: Int, picturesPerFragment: Int
    ): HevcClearCmafGridComposer.Feed {
        val nals = HevcBitstream.splitAnnexB(input.readBytes())
        val vps = nals.first { it.type == 32 }.bytes
        val sps = nals.first { it.type == 33 }.bytes
        val pps = nals.first { it.type == 34 }.bytes
        val init = HevcClearCmafInitSegmentWriter.writeSource(
            trackId = index + 1L,
            mediaTimescale = 90_000,
            vpsNal = vps,
            spsNal = sps,
            ppsNal = pps
        )
        val pictures = splitPictures(nals)
        assertEquals(50, pictures.size)
        val samples = pictures.map { picture ->
            val firstType = HevcBitstream.parseNalHeader(picture.first()).type
            HevcClearCmafFragmentWriter.Sample(
                data = lengthPrefix(picture),
                durationTicks = 3_600,
                compositionTimeOffsetTicks = 0,
                sampleFlags = if (firstType in 16..23) 0x02000000L else 0x01010000L
            )
        }
        val fragments = samples.chunked(picturesPerFragment).mapIndexed { fragmentIndex, fragmentSamples ->
            HevcClearCmafFragmentWriter.write(
                trackId = index + 1L,
                sequenceNumber = fragmentIndex.toLong() + 1L,
                baseDecodeTimeTicks = fragmentIndex.toLong() * picturesPerFragment * 3_600L,
                samples = fragmentSamples,
                sourceTrackEncrypted = false,
                sourceFragmentHasEncryptionMetadata = false
            )
        }
        assertEquals(50 / picturesPerFragment, fragments.size)
        return HevcClearCmafGridComposer.Feed(init, fragments, "synthetic-feed-$index")
    }

    private fun exportFixture(
        target: File,
        feeds: List<HevcClearCmafGridComposer.Feed>,
        output: HevcClearCmafGridComposer.Output,
    ) {
        check(target.mkdirs() || target.isDirectory)
        feeds.forEachIndexed { feed, source ->
            File(target, "feed-$feed-init.mp4").writeBytes(source.initializationSegment)
            source.mediaFragments.forEachIndexed { fragment, bytes ->
                File(target, "feed-$feed-fragment-$fragment.m4s").writeBytes(bytes)
            }
        }
        File(target, "grid-init.mp4").writeBytes(output.initializationSegment)
        output.mediaFragments.forEachIndexed { fragment, bytes ->
            File(target, "grid-fragment-$fragment.m4s").writeBytes(bytes)
        }
    }

    private fun splitPictures(nals: List<HevcBitstream.NalUnit>): List<List<ByteArray>> {
        val result = mutableListOf<List<ByteArray>>()
        var current = mutableListOf<ByteArray>()
        nals.filter { it.type in 0..31 }.forEach { nal ->
            require(nal.bytes.size >= 3) { "Truncated VCL NAL" }
            val first = (nal.bytes[2].toInt() and 0x80) != 0
            if (first) {
                if (current.isNotEmpty()) result += current
                current = mutableListOf()
            } else {
                require(current.isNotEmpty()) { "Continuation slice before first slice" }
            }
            current += nal.bytes
        }
        if (current.isNotEmpty()) result += current
        return result
    }

    private fun lengthPrefix(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        nals.forEach { nal ->
            out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(nal.size).array())
            out.write(nal)
        }
        return out.toByteArray()
    }
}

package app.grandvisor.tiled

import java.io.ByteArrayInputStream
import java.io.File
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Regression for Build 627's false CBCS protection metadata mutation alarm. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProtectedHevcCmafInitSegmentWriterTest {
    @Test fun coldInitializationRequiresExactRawBytesAndMetadata(){
        val config=CmafBoxInspector.HevcConfiguration(
            configurationVersion=1,profileSpace=0,tierFlag=false,profileIdc=1,
            compatibilityFlags=0L,constraintIndicatorFlags=0L,levelIdc=120,
            minSpatialSegmentationIdc=0,parallelismType=0,chromaFormat=1,bitDepthLuma=8,bitDepthChroma=8,
            averageFrameRate=0,constantFrameRate=0,temporalLayers=1,temporalIdNested=true,
            nalLengthSize=4,vpsCount=1,spsCount=1,ppsCount=1,
            vps=emptyList(),sps=emptyList(),pps=emptyList(),parameterSetErrors=emptyList(),
            parameterSetFingerprints=listOf("same-fingerprints"),
            rawVpsNals=listOf(byteArrayOf(64,1,2)),rawSpsNals=listOf(byteArrayOf(66,1,3)),
            rawPpsNals=listOf(byteArrayOf(68,1,4)))
        val track=CmafBoxInspector.TrackMetadata(trackId=7L,handler="vide",timescale=90_000L,
            sampleEntry="encv",originalFormat="hev1",protectionScheme="cbcs",encrypted=true,
            width=960,height=540,hevcConfiguration=config,trackEncryption=null,
            sampleEncryptionBoxPresent=false,sampleAuxiliarySizesPresent=false,sampleAuxiliaryOffsetsPresent=false,
            sampleGroupDescriptionPresent=false,sampleToGroupPresent=false)
        val first=CmafBoxInspector.Report(null,emptyList(),listOf("moov"),listOf(track),
            emptyList(),true,emptyList())
        fun report(c:CmafBoxInspector.HevcConfiguration)=first.copy(tracks=listOf(track.copy(hevcConfiguration=c)))
        val independent=config.copy(rawVpsNals=config.rawVpsNals.map{it.copyOf()},
            rawSpsNals=config.rawSpsNals.map{it.copyOf()},rawPpsNals=config.rawPpsNals.map{it.copyOf()})
        assertTrue(ProtectedHevcLiveComposition.exactColdInitialization(first,report(independent)))
        assertTrue(!ProtectedHevcLiveComposition.exactColdInitialization(first,report(independent.copy(
            rawPpsNals=listOf(byteArrayOf(68,1,5))))))
        assertTrue(!ProtectedHevcLiveComposition.exactColdInitialization(first,report(independent.copy(nalLengthSize=2))))
        assertTrue(!ProtectedHevcLiveComposition.exactColdInitialization(first,first.copy(tracks=listOf(track.copy(timescale=1000L)))))
    }

    @Test fun childBoundsIgnoreOpaquePayloadAndRejectInvalidBoxTrees(){
        val nested = box("free", drmBoxes())
        assertTrue(ProtectedHevcCmafInitSegmentWriter.signallingBoxes(nested).isEmpty())
        val truncated = u32(1) + ascii("moov") + u32(0)
        val overflow = u32(1) + ascii("moov") + ByteArray(8){-1}
        val deep = (1..18).fold(box("free",byteArrayOf())) { child, _ -> box("moov",child) }
        for (bad in listOf(truncated,overflow,deep,box("moov",u32(9)+ascii("pssh")),
            box("stsd",byteArrayOf(1,0,0,0)+u32(0)))) {
            assertThrows(IllegalArgumentException::class.java){
                ProtectedHevcCmafInitSegmentWriter.signallingBoxes(bad)
            }
        }
    }

    @Test fun equalProtectionBoxesFromIndependentParsesAreAccepted() {
        val original = drmBoxes()
        ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
            original, original.copyOf(), "bytewise preservation")
    }

    @Test fun alteredAndMissingTencPsshBoxesRemainRejected() {
        val original = drmBoxes()
        val modified = original.copyOf()
        val tencOffset = findType(modified, "tenc")
        modified[tencOffset + 11] = (modified[tencOffset + 11].toInt() xor 1).toByte()
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                original, modified, "mutated CBCS defaults")
        }.message!!.contains("sinf box 0 contents changed"))
        val modifiedPssh = original.copyOf()
        modifiedPssh[modifiedPssh.lastIndex] = 1
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                original, modifiedPssh, "mutated PSSH")
        }.message!!.contains("pssh box 0 contents changed"))
        val noPssh = original.copyOfRange(0, original.size - box("pssh", ByteArray(24)).size)
        assertTrue(assertThrows(IllegalArgumentException::class.java) {
            ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                original, noPssh, "missing PSSH")
        }.message!!.contains("pssh box count changed"))
    }

    @Test fun protectedInitRewritePreservesCbcsHvc1AndHev1ForExpandedGrid() {
        val path = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("CI must provision generated Kvazaar tile fixtures", !path.isNullOrBlank())
        val file = File(path!!, "source_tiled_2x2.hevc")
        assumeTrue("Generated HEVC 2x2 fixture missing", file.isFile)
        val nals = HevcBitstream.splitAnnexB(file.readBytes())
        val vpsNal = nals.first { it.type == 32 }.bytes
        val spsNal = nals.first { it.type == 33 }.bytes
        val ppsNal = nals.first { it.type == 34 }.bytes
        val vps = HevcParameterSets.parseVps(vpsNal)
        val sps = HevcParameterSets.parseSps(spsNal)
        val pps = HevcParameterSets.parsePps(ppsNal, sps)
        val cols = requireNotNull(pps.tileColumnWidthsInCtbs)
        val rows = requireNotNull(pps.tileRowHeightsInCtbs)
        val filter = requireNotNull(pps.loopFilterAcrossTiles)
        fun output(width: Int, height: Int, columns: List<Int>, heights: List<Int>) =
            HevcOutputParameterSetWriter.generate(
                vpsNal, spsNal, ppsNal,
                HevcOutputParameterSetWriter.Request(
                    vps.vpsId, sps.spsId, pps.ppsId,
                    width, height, columns, heights, filter, 25,
                    uncroppedOutputPicture = true
                )
            )
        val sourceOutput = output(sps.picWidthInCtbs * sps.ctbSize,
            sps.picHeightInCtbs * sps.ctbSize, cols, rows)
        val atlas = output(sps.picWidthInCtbs * sps.ctbSize * 2,
            sps.picHeightInCtbs * sps.ctbSize * 2, cols + cols, rows + rows)
        val clear = HevcClearCmafInitSegmentWriter.write(
            HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, sourceOutput))
        for (originalFormat in listOf("hvc1", "hev1")) {
            val protectedInit = protectInit(clear, originalFormat)
            val moov = findType(protectedInit,"moov")-4
            val originalSize = readU32(protectedInit,moov)
            val extended = protectedInit.copyOfRange(0,moov) + u32(1) + ascii("moov") +
                u32(0) + u32(originalSize+8) + protectedInit.copyOfRange(moov+8,protectedInit.size)
            val snapshot = extended.copyOf()
            val large = ProtectedHevcCmafInitSegmentWriter.rewrite(extended,atlas)
            assertArrayEquals(snapshot,extended)
            assertEquals(1,readU32(large,moov))
            assertEquals(originalSize+8+large.size-extended.size,readU32(large,moov+12))
            val before = CmafBoxInspector.inspect(protectedInit)
            assertTrue(before.errors.toString(), before.errors.isEmpty())
            assertTrue(before.tracks.single().encrypted)
            val result = ProtectedHevcCmafInitSegmentWriter.rewrite(
                protectedInit, atlas, "generated protected 4-feed atlas")
            val after = CmafBoxInspector.inspect(result)
            assertTrue(after.errors.toString(), after.errors.isEmpty())
            val sourceTrack = before.tracks.single()
            val outputTrack = after.tracks.single()
            assertEquals("encv", outputTrack.sampleEntry)
            assertEquals(originalFormat, outputTrack.originalFormat)
            assertEquals("cbcs", outputTrack.protectionScheme)
            assertEquals(sourceTrack.trackEncryption, outputTrack.trackEncryption)
            assertEquals(sourceTrack.trackId, outputTrack.trackId)
            assertEquals(sourceTrack.timescale, outputTrack.timescale)
            assertEquals(HevcParameterSets.parseSps(atlas.sps).displayWidth, outputTrack.width)
            assertEquals(HevcParameterSets.parseSps(atlas.sps).displayHeight, outputTrack.height)
            ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                protectedInit, result, "independent CBCS output proof")
        }
    }


    @Test fun protectedDashDefaultKidMatchesValidatedTencVersionZeroAndOne() {
        val directory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("CI must create HEVC synthetic tile fixtures", !directory.isNullOrBlank())
        val file = File(directory!!, "source_tiled_2x2.hevc")
        assumeTrue("HEVC fixture missing", file.isFile)
        val nals = HevcBitstream.splitAnnexB(file.readBytes())
        val vps = nals.first { it.type == 32 }.bytes
        val sps = nals.first { it.type == 33 }.bytes
        val pps = nals.first { it.type == 34 }.bytes
        val v = HevcParameterSets.parseVps(vps)
        val s = HevcParameterSets.parseSps(sps)
        val p = HevcParameterSets.parsePps(pps, s)
        val params = HevcOutputParameterSetWriter.generate(
            vps, sps, pps, HevcOutputParameterSetWriter.Request(
                v.vpsId, s.spsId, p.ppsId, s.width, s.height,
                requireNotNull(p.tileColumnWidthsInCtbs),
                requireNotNull(p.tileRowHeightsInCtbs),
                requireNotNull(p.loopFilterAcrossTiles), 25
            ))
        val clear = HevcClearCmafInitSegmentWriter.write(
            HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, params))
        for (version in 0..1) {
            val init = ProtectedHevcCmafInitSegmentWriter.rewrite(
                protectInit(clear, "hev1", version), params)
            val track = CmafBoxInspector.inspect(init).tracks.single()
            assertEquals(version, track.trackEncryption?.version)
            assertEquals("23232323-2323-2323-2323-232323232323",
                ProtectedHevcComposedDashPackageBuilder.readDefaultKid(init))
        }
    }

    @Test fun protectedCmafFragmentDashPackageAndMedia3ParserAgreeOnCbcsAndPssh() {
        val directory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("CI must create HEVC synthetic tile fixtures", !directory.isNullOrBlank())
        val file = File(directory!!, "source_tiled_2x2.hevc")
        assumeTrue("HEVC fixture missing", file.isFile)
        val nals = HevcBitstream.splitAnnexB(file.readBytes())
        val vps = nals.first { it.type == 32 }.bytes
        val sps = nals.first { it.type == 33 }.bytes
        val pps = nals.first { it.type == 34 }.bytes
        val v = HevcParameterSets.parseVps(vps)
        val s = HevcParameterSets.parseSps(sps)
        val p = HevcParameterSets.parsePps(pps, s)
        val params = HevcOutputParameterSetWriter.generate(
            vps, sps, pps, HevcOutputParameterSetWriter.Request(
                v.vpsId, s.spsId, p.ppsId, s.width, s.height,
                requireNotNull(p.tileColumnWidthsInCtbs),
                requireNotNull(p.tileRowHeightsInCtbs),
                requireNotNull(p.loopFilterAcrossTiles), 25
            ))
        val clear = HevcClearCmafInitSegmentWriter.write(
            HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, params))
        val init = ProtectedHevcCmafInitSegmentWriter.rewrite(
            protectInit(clear, "hev1"), params)
        val nal = nals.first { it.type in 16..21 }.bytes
        require(nal.size > 16)
        val sample = u32(nal.size) + nal
        val iv = ByteArray(16) { 0x19.toByte() }
        val request = ProtectedHevcCmafFragmentWriter.Request(
            trackId = 7L, baseDecodeTimeTicks = 900_000L,
            sequenceNumber = 1L, perSampleIvSize = 16,
            samples = listOf(ProtectedHevcCmafFragmentWriter.Sample(
                sampleBytes = sample,
                subsampleRanges = listOf(CmafBoxInspector.SubsampleEncryptionRange(
                    sample.size - 16, 16L)),
                perSampleIvBytes = iv,
                perSampleIvIdentity = ProtectedValueFingerprint.fromBytes("iv", iv),
                durationTicks = 3_600L, sampleFlags = 0x02000000L,
                compositionOffsetTicks = 0L
            ))
        )
        val media = ProtectedHevcCmafFragmentWriter.write(init, request)
        val received = ByteArray(media.size)
        val report = CmafBoxInspector.inspect(media,CmafBoxInspector.inspect(init))
        val hevc = requireNotNull(CmafBoxInspector.inspect(init).tracks.single().hevcConfiguration)
        val mdatHeader = findType(media,"mdat") + 4
        media.copyInto(received, endIndex = mdatHeader)
        ProtectedHevcCmafSampleExtractor.openPrefix(init,received,mdatHeader,hevc){true}!!.use{prefix->
            var visits=0
            prefix.advance(mdatHeader){_,_->visits++}
            assertEquals(0,visits)
            assertTrue(!prefix.matchesComplete(received,report))
            media.copyInto(received, destinationOffset=mdatHeader,startIndex=mdatHeader)
            prefix.advance(received.size-1){_,_->visits++}
            assertEquals(0,visits)
            prefix.advance(received.size){_,extracted->
                visits++
                assertArrayEquals(sample,extracted.sampleBytes)
                assertArrayEquals(iv,extracted.perSampleIvBytes)
            }
            assertEquals(1,visits)
            assertTrue(prefix.matchesComplete(received,report))
            assertTrue(!prefix.matchesComplete(received.copyOf(),report))
        }
        received.fill(0)
        val outputSps = HevcParameterSets.parseSps(params.sps)
        val window = ProtectedHevcLiveComposition.OutputWindow(
            initializationSegment = init,
            fragments = listOf(ProtectedHevcLiveComposition.OutputFragment(
                sequenceNumber = 1L, mediaFragment = media, timescale = 90_000L,
                baseDecodeTimeTicks = 900_000L, durationTicks = 3_600L,
                sampleCount = 1, width = outputSps.displayWidth,
                height = outputSps.displayHeight,
                alignmentOffsetsMillis = emptyMap()
            ))
        )
        val uuid = "edef8ba979d64acea3c827dcd51d21ed"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val pssh = box("pssh", byteArrayOf(0, 0, 0, 0) + uuid + u32(0))
        val expectedInit = init.copyOf()
        val expectedMedia = media.copyOf()
        val endpoint = ProtectedHevcLiveDashSource()
        try {
            fun bad(windowScale:Long,dts:Long,duration:Long) = ProtectedHevcLiveComposition.OutputWindow(
                init.copyOf(),listOf(window.fragments.single().copy(mediaFragment=media.copyOf(),
                    timescale=windowScale,baseDecodeTimeTicks=dts,durationTicks=duration)))
            for (invalid in listOf(bad(45_000,900_000,3_600),bad(90_000,900_001,3_600),
                bad(90_000,900_000,3_599))) {
                assertThrows(IllegalArgumentException::class.java){ endpoint.publish(invalid,pssh) }
                assertThrows(IllegalArgumentException::class.java){ endpoint.clockAnchor() }
            }
            val unsupported = pssh.copyOf().also { it[8]=2 }
            assertThrows(IllegalArgumentException::class.java){ endpoint.publish(window.detached(),unsupported) }
            endpoint.publish(window.detached(),pssh)
            val anchor=endpoint.clockAnchor()
            assertEquals(90_000L,anchor.timescale)
            assertEquals(900_000L,anchor.presentationOffsetTicks)
            assertThrows(IllegalArgumentException::class.java){endpoint.publish(bad(90_000,900_001,3_600),pssh)}
            assertEquals(anchor,endpoint.clockAnchor())

            // A fixture origin supplies one independently addressable unit
            // and a later box. Keep that tail unread across publication.
            val next = ProtectedHevcCmafFragmentWriter.write(init,
                request.copy(baseDecodeTimeTicks = 903_600L, sequenceNumber = 2L))
            val tail = box("free", byteArrayOf(7))
            val originUri = Uri.parse("https://fixture.invalid/segment.m4s")
            val endpointUri = Uri.parse("https://fixture.invalid/segment-2.m4s")
            val player = endpoint.dataSourceFactory().createDataSource()
            val incumbent = endpoint.dataSourceFactory().createDataSource()
            val fullBody = next + tail
            var originBytes = 0
            var originEnded = false
            var offered = 0
            val reader = CmafHttpReader(DataSource.Factory {
                val origin = ByteArrayDataSource(fullBody)
                object : DataSource by origin, app.grandvisor.PlanRHttpStatus {
                    override fun planRResponseCode() = 206
                    override fun getResponseHeaders() =
                        mapOf("Content-Range" to listOf("bytes 0-${next.lastIndex}/${fullBody.size}"))
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val count = origin.read(buffer, offset, if (originBytes == 0) minOf(next.size, length) else length)
                        if (count > 0) originBytes += count
                        if (count == C.RESULT_END_OF_INPUT) originEnded = true
                        return count
                    }
                }
            })
            try {
                val key = ProtectedSuccessorPublicationGate.Key(endpoint, "fixture", 2, 40_000L, anchor)
                val gate = ProtectedSuccessorPublicationGate(key)
                val response = reader.read(DataSpec.Builder().setUri(originUri).setLength(next.size.toLong()).build(),
                    fullBody.size, verifyEnd = true, validateContainerFraming = true, onFramedProtectedUnit = { candidate ->
                        assertTrue(candidate.exactBoundedRange)
                        offered++
                        assertEquals(next.size, originBytes)
                        assertTrue(!originEnded)
                        val first = candidate.takeBytes()
                        assertArrayEquals(next, first)
                        ProtectedHevcCmafSampleExtractor.extract(init, first, setOf(0)).use { verified ->
                            assertEquals(903_600L, verified.baseDecodeTimeTicks)
                            assertArrayEquals(sample, verified.samples.single().sampleBytes)
                        }
                        val suffix = ProtectedHevcLiveComposition.OutputWindow(
                            init.copyOf(), listOf(window.fragments.single().copy(
                                sequenceNumber = 2L, mediaFragment = first, baseDecodeTimeTicks = 903_600L)))
                        var appended = false
                        try {
                            val boundary = requireNotNull(endpoint.nextUnservedBoundary(suffix, pssh, endpoint.codecFormatId, anchor))
                            assertEquals(media.size.toLong(),
                                incumbent.open(DataSpec(Uri.parse("https://fixture.invalid/segment-1.m4s"))))
                            assertTrue(!endpoint.publishAtBoundary(suffix, pssh, boundary) { false })
                            assertThrows(java.io.IOException::class.java) { player.open(DataSpec(endpointUri)) }
                            appended = gate.attempt(key) {
                                if (endpoint.publishAtBoundary(suffix, pssh, boundary))
                                    ProtectedSuccessorPublicationGate.PublisherResult.PUBLISHED
                                else ProtectedSuccessorPublicationGate.PublisherResult.NOT_PUBLISHED
                            } == ProtectedSuccessorPublicationGate.Result.PUBLISHED
                            assertTrue(appended)
                            assertEquals(next.size.toLong(), player.open(DataSpec(endpointUri)))
                            assertArrayEquals(next, DataSourceUtil.readToEnd(player))
                            assertArrayEquals(expectedMedia, DataSourceUtil.readToEnd(incumbent))
                        } finally {
                            if (!appended) suffix.zero()
                        }
                    })
                assertEquals(1, offered)
                assertTrue(originEnded)
                assertEquals(next.size, originBytes)
                assertArrayEquals(next, response.bytes)
                assertEquals(ProtectedSuccessorPublicationGate.Result.ALREADY_PUBLISHED,
                    gate.attempt(key) { error("EOF must not append the successor again") })
            } finally {
                incumbent.close()
                player.close()
            }
        } finally { endpoint.release() }
        val pkg = ProtectedHevcComposedDashPackageBuilder.build(
            window, pssh, 900_000L, 1_795_233_600_000L
        )
        try {
            // Preflight must validate identical CBCS/MPD metadata without
            // cloning or clearing any of the real protected output fragments.
            val checked = ProtectedHevcComposedDashPackageBuilder.build(
                window, pssh, 900_000L, 1_795_233_600_000L,
                validationOnly = true
            )
            assertEquals(pkg.manifest, checked.manifest)
            assertTrue(checked.resources.isEmpty())
            checked.zero() // Must not mutate the preflight caller-owned bytes.
            assertArrayEquals(expectedInit,window.initializationSegment)
            assertArrayEquals(expectedMedia,window.fragments.single().mediaFragment)
            val receiverManifest = ProtectedHevcComposedDashPackageBuilder.build(
                window, pssh, 900_000L, 1_795_233_600_000L,
                validationOnly = true, describeConstantFrameRate = true
            )
            val receiverVideo = DashManifestParser().parse(Uri.parse("https://pitwall.example/manifest.mpd"),
                ByteArrayInputStream(receiverManifest.manifest.toByteArray(Charsets.UTF_8)))
                .getPeriod(0).adaptationSets.single().representations.single().format
            assertEquals(25f, receiverVideo.frameRate, 0.01f)
            assertThrows(IllegalArgumentException::class.java) {
                ProtectedHevcComposedDashPackageBuilder.build(
                    window, pssh, 900_000L, 1_795_233_600_000L,
                    validationOnly = true, takeOwnership = true
                )
            }
            assertTrue(pkg.manifest.contains(
                "cenc:default_KID=\"23232323-2323-2323-2323-232323232323\""))
            assertTrue(pkg.manifest.contains("value=\"cbcs\""))
            assertTrue(pkg.manifest.contains("urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"))
            assertEquals(1, pkg.fragmentCount)
            assertEquals(1, pkg.sampleCount)
            assertTrue(pkg.resources.getValue("init.mp4").contentEquals(init))
            assertTrue(pkg.resources.getValue("segment-1.m4s").contentEquals(media))
            val parsed = DashManifestParser().parse(
                Uri.parse("https://pitwall.example/manifest.mpd"),
                ByteArrayInputStream(pkg.manifest.toByteArray(Charsets.UTF_8))
            )
            val format = parsed.getPeriod(0).adaptationSets
                .single().representations.single().format
            assertEquals("video/hevc", format.sampleMimeType)
            assertEquals("cbcs", format.drmInitData?.schemeType)
            assertTrue((format.drmInitData?.schemeDataCount ?: 0) > 0)
        } finally {
            pkg.zero()
            window.zero()
        }
    }


    @Test fun rollingBoundaryRequiresUnservedContiguousSapAndPreservesPriorReaders() {
        // VPS/SPS/PPS from the synthetic source_tiled_2x2 fixture. Payloads
        // exercise container timing and ownership only, never a real CDM.
        fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val vps = hex("40010c02ffff0160000003008000000300000300ba0000170240")
        val sps = hex("4201020160000003008000000300000300ba0000a00808081717924ca20100000303e8000061a808")
        val pps = hex("4401c07184949920")
        val size = HevcParameterSets.parseSps(sps)
        val clear = HevcClearCmafInitSegmentWriter.writeSource(7L, 90_000L, vps, sps, pps)
        for (isClear in listOf(true, false)) {
            val init = if (isClear) clear else protectInit(clear, "hev1")
            val pssh = if (isClear) null else byteArrayOf(1, 2, 3)
            val source = ProtectedHevcLiveDashSource(clearOutput = isClear)
            fun window(number: Long, dts: Long = 900_000L + (number-1)*3600,
                       flags: Long = 0x02000000L, offset: Long = 0L, duration: Long = 3_600L,
                       written: Long = number): ProtectedHevcLiveComposition.OutputWindow {
                val data = u32(32) + ByteArray(32) { number.toByte() }
                val iv = ByteArray(16) { number.toByte() }
                val media = if (isClear) HevcClearCmafFragmentWriter.write(7L, written, dts,
                    listOf(HevcClearCmafFragmentWriter.Sample(data, duration, offset, flags)), false, false)
                else ProtectedHevcCmafFragmentWriter.write(init,
                    ProtectedHevcCmafFragmentWriter.Request(7L, dts, written, 16, listOf(
                        ProtectedHevcCmafFragmentWriter.Sample(data,
                            listOf(CmafBoxInspector.SubsampleEncryptionRange(data.size - 16, 16L)), iv,
                            ProtectedValueFingerprint.fromBytes("iv", iv), duration, flags, offset))))
                return ProtectedHevcLiveComposition.OutputWindow(init.copyOf(), listOf(
                    ProtectedHevcLiveComposition.OutputFragment(number, media, 90_000L, dts, duration,
                        1, size.displayWidth, size.displayHeight, emptyMap())))
            }
            fun open(name: String) = source.dataSourceFactory().createDataSource().also {
                it.open(androidx.media3.datasource.DataSpec(Uri.parse("https://example.test/$name")))
            }
            fun read(input: androidx.media3.datasource.DataSource): ByteArray {
                val bytes = ByteArray(64 * 1024)
                return try { bytes.copyOf(input.read(bytes, 0, bytes.size)) } finally { input.close() }
            }
            try {
                val old = window(1)
                val original = old.fragments.single().copyMediaBytes()
                source.publish(old, pssh)
                val clock = source.clockAnchor()
                val id = source.codecFormatId
                val next = window(2)
                fun check(input: ProtectedHevcLiveComposition.OutputWindow) =
                    source.nextUnservedBoundary(input, pssh, id, clock)
                assertTrue(source.nextUnservedBoundary(next, pssh, "other", clock) == null)
                assertTrue(source.nextUnservedBoundary(next, pssh, id, clock.copy(availabilityStartMs = 1L)) == null)
                for (invalid in listOf(window(1), window(3), window(2, dts = 903_601L),
                    window(2, written = 1), window(2, flags = 0x01010000L), window(2, offset = 1),
                    window(2, duration = 1_800L), window(2).copy(initializationSegment = init + box("free", u32(0))))) {
                    assertTrue(check(invalid) == null)
                    invalid.zero()
                }
                val stale = requireNotNull(check(next))
                source.publish(window(1), pssh)
                assertTrue(!source.publishAtBoundary(next, pssh, stale))
                val boundary = requireNotNull(check(next))
                assertEquals(2L, boundary.sequenceNumber)
                assertEquals(903_600L, boundary.decodeTimeTicks)
                assertEquals(40_000L, boundary.presentationTimeUs)
                if (!isClear) assertTrue(!source.publishAtBoundary(next, byteArrayOf(4), boundary))
                assertArrayEquals(init, next.initializationSegment)
                var ownershipChecks = 0
                assertTrue(!source.publishAtBoundary(next, pssh, boundary) { ++ownershipChecks == 1 })
                assertEquals(2, ownershipChecks)
                assertArrayEquals(init, next.initializationSegment)
                assertTrue(source.publishAtBoundary(next, pssh, boundary))
                assertTrue(!source.publishAtBoundary(next, pssh, boundary))
                val manifest = read(open("manifest.mpd")).decodeToString()
                assertTrue(manifest.contains("segment-1.m4s") && manifest.contains("segment-2.m4s"))
                assertArrayEquals(original, read(open("segment-1.m4s")))
                val held = open("segment-1.m4s")
                source.publish(window(3), pssh)
                assertArrayEquals(original, read(held))
                assertThrows(java.io.IOException::class.java) { open("segment-1.m4s") }
                assertEquals(clock, source.clockAnchor())
            } finally { source.release() }
        }
    }

    @Test fun progressiveNativeCandidateCacheRequiresExactSampleAndGeometry() {
        val sets=List(3){i->byteArrayOf(0x40,1,i.toByte())}
        val source=listOf(sets)
        val sample=ByteArray(12){0x18}
        val mapped=ProtectedHevcSampleLayout.NalUnit(0,0,4,8,19,0,1,4,
            listOf(ProtectedHevcSampleLayout.ProtectionRange(0,4,true),
                ProtectedHevcSampleLayout.ProtectionRange(4,4,false)))
        val input=NativeProtectedPlan.BatchInput(0,sample,mapped,3,0,true)
        var calls=0
        val cache=NativeProtectedPlan.EarlySlices(source,sets){packet,kind->
            calls++
            assertEquals(3,kind)
            assertEquals(3,ByteBuffer.wrap(packet,packet.size-7,4).int)
            ByteBuffer.allocate(14).putInt(1).putInt(6).putInt(3).put(byteArrayOf(0x26,1)).array()
        }
        try{
            cache.prefetch(listOf(input)){true}
            assertEquals(1,calls)
            assertTrue(cache.take(source,sets,listOf(input.copy(sample=sample.copyOf())))==null)
            assertTrue(cache.take(source,sets,listOf(input.copy(destination=1)))==null)
            assertTrue(cache.take(source,listOf(byteArrayOf(1,2,3))+sets.drop(1),listOf(input))==null)
            val accepted=checkNotNull(cache.take(source,sets,listOf(input)))
            assertEquals(1,accepted.size)
            assertArrayEquals(byteArrayOf(0x26,1),accepted.first().prefix)
            accepted.first().prefix.fill(0)
            assertTrue(cache.take(source,sets,listOf(input))==null)
            // Cold first-fragment differential proof must identify the same
            // source parameter sets, sample object, range, address and splice.
            cache.prefetch(listOf(input)){true}
            assertEquals(2,calls)
            assertTrue(cache.takeReference(sets,sets,sample.copyOf(),mapped,3,0,true,null)==null)
            assertTrue(cache.takeReference(sets,sets,sample,mapped,3,1,true,null)==null)
            assertTrue(cache.takeReference(sets,sets,sample,mapped,3,0,true,true)==null)
            assertTrue(cache.takeReference(sets,listOf(byteArrayOf(1,2,3))+sets.drop(1),
                sample,mapped,3,0,true,null)==null)
            val cold=checkNotNull(cache.takeReference(sets,sets,sample,mapped,3,0,true,null))
            assertEquals(input,cold.input)
            assertArrayEquals(byteArrayOf(0x26,1),cold.prefix)
            cold.prefix.fill(0)
            assertTrue(cache.takeReference(sets,sets,sample,mapped,3,0,true,null)==null)
        }finally{cache.clear()}
    }

    @Test fun cancelledProtectedWriteDoesNotInspectOrAllocateAnInvalidFragment() {
        val request = ProtectedHevcCmafFragmentWriter.Request(7L, 0L, 1L, 16, emptyList())
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            ProtectedHevcCmafFragmentWriter.writeOwned(ByteArray(0), request, isCurrent = { false })
        }
    }

    @Test fun protectedRotationKeepsOldOutputOnRejectionAndCommitsRetryExactlyOnce() {
        val directory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("CI must generate real HEVC fixtures", !directory.isNullOrBlank())
        val source = File(directory!!, "source_tiled_2x2.hevc")
        assumeTrue("Generated source fixture missing", source.isFile)
        val nals = HevcBitstream.splitAnnexB(source.readBytes())
        val vps = nals.single { it.type == 32 }.bytes
        val sps = nals.single { it.type == 33 }.bytes
        val pps = nals.single { it.type == 34 }.bytes
        val v = HevcParameterSets.parseVps(vps)
        val s = HevcParameterSets.parseSps(sps)
        val p = HevcParameterSets.parsePps(pps, s)
        val params = HevcOutputParameterSetWriter.generate(vps, sps, pps,
            HevcOutputParameterSetWriter.Request(
                v.vpsId, s.spsId, p.ppsId, s.width, s.height,
                requireNotNull(p.tileColumnWidthsInCtbs),
                requireNotNull(p.tileRowHeightsInCtbs),
                requireNotNull(p.loopFilterAcrossTiles), 25
            )
        )
        val init = ProtectedHevcCmafInitSegmentWriter.rewrite(
            protectInit(HevcClearCmafInitSegmentWriter.write(
                HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, params)), "hev1"), params)
        val samples=nals.filter { it.type in 0..31 }.take(24).chunked(4).mapIndexed { i, slices ->
            val iv=ByteArray(16) { (i + 1).toByte() }
            val bytes=slices.fold(byteArrayOf()) { out, nal -> out + u32(nal.bytes.size) + nal.bytes }
            val ranges=slices.map { CmafBoxInspector.SubsampleEncryptionRange(it.bytes.size+3,1L) }
            ProtectedHevcCmafFragmentWriter.Sample(bytes,ranges,iv,ProtectedValueFingerprint.fromBytes("iv",iv),
                3_600L,if(i==0)0x02000000L else 0x01010000L,0)
        }
        val group="rotation"
        val labels=listOf("programme","driver")
        val engine=ProtectedHevcLiveComposition
        fun install(label:String, bytes:ByteArray) {
            engine.recordCmafResponse(group,label,bytes,CmafBoxInspector.inspect(bytes))
        }
        fun mediaGroup(bytes:ByteArray,seq:Long):List<ProtectedHevcLiveComposition.AlignedMedia> {
            val media=ProtectedHevcCmafFragmentWriter.write(bytes,ProtectedHevcCmafFragmentWriter.Request(
                7L, (seq-1)*samples.size*3600L,seq,16,samples))
            val report=CmafBoxInspector.inspect(media,CmafBoxInspector.inspect(bytes))
            return labels.map { ProtectedHevcLiveComposition.AlignedMedia(it,media.copyOf(),report) }
        }
        fun capture(bytes:ByteArray,seq:Long)=engine.recordAlignedMediaGroup(group,mediaGroup(bytes,seq))
        val exactGroup = "early-indexed-rotation"
        val indexedMedia = mediaGroup(init, 1).first().bytes
        val indexedManifest = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT0.24S" minBufferTime="PT0.1S">
              <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hev1.1.6.L93.B0">
                <Representation id="indexed" width="${s.displayWidth}" height="${s.displayHeight}" bandwidth="1000000">
                  <SegmentList timescale="90000" duration="${samples.size * 3600}">
                    <Initialization sourceURL="init.mp4"/>
                    <SegmentURL media="indexed.m4s" mediaRange="0-${indexedMedia.lastIndex}"/>
                  </SegmentList>
                </Representation>
              </AdaptationSet></Period>
            </MPD>
        """.trimIndent().toByteArray()
        val releaseOriginEnd = java.util.concurrent.CountDownLatch(1)
        val originAtEnd = java.util.concurrent.CountDownLatch(labels.size)
        val indexedFactory = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(indexedManifest), app.grandvisor.PlanRHttpStatus {
                private lateinit var active: ByteArrayDataSource
                private var mediaResource = false
                private var bytesRead = 0
                override fun open(spec: DataSpec): Long {
                    val bytes = when (spec.uri.lastPathSegment) {
                        "programme.mpd", "driver.mpd" -> indexedManifest
                        "init.mp4" -> init
                        "indexed.m4s" -> indexedMedia
                        else -> error("Unrecognized fixture origin request")
                    }
                    mediaResource = bytes === indexedMedia
                    return ByteArrayDataSource(bytes).also { active = it }.open(spec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (mediaResource && bytesRead == indexedMedia.size) {
                        originAtEnd.countDown()
                        check(releaseOriginEnd.await(8, java.util.concurrent.TimeUnit.SECONDS))
                    }
                    return active.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
                }
                override fun getUri() = active.uri
                override fun planRResponseCode() = if (mediaResource) 206 else 200
                override fun getResponseHeaders() = if (mediaResource)
                    mapOf("Content-Range" to listOf("bytes 0-${indexedMedia.lastIndex}/${indexedMedia.size}"))
                else emptyMap()
                override fun close() { if (::active.isInitialized) active.close() }
            }
        }
        engine.selectFeeds(exactGroup, labels, fullPictures = true)
        val indexedCapture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = indexedFactory)
        try {
            runBlocking {
                val earlyResult = CompletableDeferred<F1DashFeedCapture.Snapshot>()
                var earlyCallbacks = 0
                val authoritative = async {
                    indexedCapture.captureFiniteSuccessor(exactGroup,
                        labels.map { F1DashFeedCapture.Feed(it, "https://example.test/$it.mpd") },
                        0L, 0L) {
                        earlyCallbacks++
                        earlyResult.complete(it)
                    }
                }
                try {
                    val early = kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                        kotlinx.coroutines.selects.select<F1DashFeedCapture.Snapshot?> {
                            earlyResult.onAwait { it }
                            authoritative.onAwait { null }
                        }
                    }
                    if (early == null) {
                        val pendingEof = originAtEnd.count
                        val beforeEof = engine.status(exactGroup)
                        releaseOriginEnd.countDown()
                        val result = withTimeout(4_000L) { authoritative.await() }
                        error("Expected early output. EOF lanes remaining=$pendingEof, before EOF=$beforeEof, final=${result.detail ?: result.compositionStatus}")
                    }
                    assertEquals(2, early.capturedFeeds)
                    assertTrue(!authoritative.isCompleted)
                    val version = engine.latestOutputVersion(exactGroup)
                    val firstOutput = requireNotNull(engine.outputWindow(exactGroup))
                    try {
                        assertEquals(1L, firstOutput.fragments.single().sequenceNumber)
                        assertEquals(samples.size, firstOutput.fragments.single().sampleCount)
                    } finally { firstOutput.zero() }
                    releaseOriginEnd.countDown()
                    val complete = withTimeout(4_000L) { authoritative.await() }
                    assertEquals(complete.detail ?: complete.compositionStatus, 2, complete.capturedFeeds)
                    assertEquals(version, engine.latestOutputVersion(exactGroup))
                    assertEquals(1, earlyCallbacks)
                } finally { releaseOriginEnd.countDown() }
            }
        } finally {
            indexedCapture.reset()
            engine.clearSelection(exactGroup, discardInitialization = true)
        }
        val reservedGroup = "reserved-programme"
        engine.selectFeeds(reservedGroup, listOf(labels.first()), fullPictures = true, reserveProgrammeSlot = true)
        try {
            val programmeMedia = mediaGroup(init, 1).first().bytes
            val manifest = """
                <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT0.24S" minBufferTime="PT0.1S">
                  <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hev1.1.6.L93.B0">
                    <Representation id="programme" width="${s.displayWidth}" height="${s.displayHeight}" bandwidth="1000000">
                      <SegmentTemplate timescale="90000" initialization="init.mp4" media="programme.m4s">
                        <SegmentTimeline><S t="0" d="${samples.size * 3600}"/></SegmentTimeline>
                      </SegmentTemplate>
                    </Representation>
                  </AdaptationSet></Period>
                </MPD>
            """.trimIndent().toByteArray()
            val observedPaths = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val factory = androidx.media3.datasource.DataSource.Factory {
                object : androidx.media3.datasource.DataSource by androidx.media3.datasource.ByteArrayDataSource(manifest) {
                    private lateinit var active: androidx.media3.datasource.ByteArrayDataSource
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        val path = requireNotNull(spec.uri.lastPathSegment)
                        observedPaths += path
                        val bytes = when (path) {
                            "programme.mpd" -> manifest
                            "init.mp4" -> init
                            "programme.m4s" -> programmeMedia
                            else -> throw java.io.IOException("Unexpected fixture path")
                        }
                        return androidx.media3.datasource.ByteArrayDataSource(bytes).also { active = it }.open(spec)
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int) = active.read(buffer, offset, length)
                    override fun getUri() = active.uri
                    override fun close() { if (::active.isInitialized) active.close() }
                }
            }
            val programmeCapture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            try {
                val result = kotlinx.coroutines.runBlocking {
                    programmeCapture.captureAtPosition(reservedGroup,
                        listOf(F1DashFeedCapture.Feed(labels.first(), "https://example.test/programme.mpd")), 0L)
                }
                assertEquals(result.detail ?: result.compositionStatus, 1, result.capturedFeeds)
                assertEquals(1, observedPaths.count { it == "programme.m4s" })
            } finally { programmeCapture.reset() }
            val window = requireNotNull(engine.outputWindow(reservedGroup)) { engine.status(reservedGroup) }
            try {
                val layout = ProtectedHevcSceneGeometry.fromWindow(window, feeds = 1)
                assertEquals(2, layout.geometry.atlasColumns * layout.geometry.atlasRows)
                val sceneOwner = Any()
                val descriptor = ProtectedHevcSceneGeometry.descriptor(layout, sceneOwner, labels.take(1), null)
                val scene = descriptor.scene(640f, 360f,
                    listOf(app.grandvisor.scene.VideoWindow(1, 0, 0f, 0f, 640f, 360f, 0f)))
                assertEquals(labels.take(1), descriptor.sourceLabels)
                assertEquals(2, scene.sources)
                assertEquals(1, scene.quads().size)
                assertTrue(descriptor.ownsReplay(sceneOwner, labels.take(1)))
                assertEquals(1L, window.publicationVersion)
                assertEquals(setOf(labels.first()), window.fragments.single().sourceSizes.keys)
                ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                    init, window.initializationSegment, "reserved programme slot")
                val sourcePlayer = ProtectedHevcLiveDashSource()
                val successorGroup = "reserved-programme-first-camera"
                try {
                    val programmeBytes = window.fragments.single().copyMediaBytes()
                    val pssh = byteArrayOf(1, 2, 3)
                    sourcePlayer.publish(requireNotNull(engine.outputWindow(reservedGroup)), pssh)
                    val programmeClock = sourcePlayer.clockAnchor()
                    engine.selectFeeds(successorGroup, labels, fullPictures = true)
                    labels.forEach { engine.recordCmafResponse(successorGroup, it, init, CmafBoxInspector.inspect(init)) }
                    engine.recordAlignedMediaGroup(successorGroup, mediaGroup(init, 1))
                    engine.recordAlignedMediaGroup(successorGroup, mediaGroup(init, 2))
                    val produced = requireNotNull(engine.outputWindow(successorGroup)) { engine.status(successorGroup) }
                    val successor = produced.copy(fragments = listOf(produced.fragments.last()))
                    try {
                        val nextLayout = ProtectedHevcSceneGeometry.fromWindow(successor, feeds = 2)
                        assertEquals(layout, nextLayout)
                        val boundary = requireNotNull(sourcePlayer.nextUnservedBoundary(
                            successor, pssh, sourcePlayer.codecFormatId, programmeClock))
                        assertEquals(240_000L, boundary.presentationTimeUs)
                        val format = sourcePlayer.codecFormatId
                        val current = ProtectedHevcSceneGeometry.descriptor(layout, sceneOwner, labels.take(1), format)
                        val next = ProtectedHevcSceneGeometry.descriptor(
                            nextLayout, sceneOwner, labels, format, current.generation)
                        val incumbent = current.scene(scene.width, scene.height, scene.windows)
                        val target = next.scene(scene.width, scene.height, scene.windows +
                            app.grandvisor.scene.VideoWindow(2, 1, 320f, 0f, 320f, 180f, 1f))
                        val fence = app.grandvisor.scene.SceneAtlasFrameFence()
                        val surface = Any()
                        fence.install(current, incumbent)
                        assertTrue(fence.attach(surface, current.generation))
                        assertTrue(fence.acknowledgeOutput(surface))
                        assertTrue(fence.stageAtPresentationTime(current, next, target,
                            boundary.presentationTimeUs, incumbent))
                        assertTrue(sourcePlayer.publishAtBoundary(successor, pssh, boundary) {
                            fence.ownsUnservedBoundary(next, boundary.presentationTimeUs)
                        })
                        val lateProgramme = requireNotNull(engine.outputWindow(reservedGroup))
                        assertThrows(java.util.concurrent.CancellationException::class.java) {
                            sourcePlayer.publish(lateProgramme, pssh)
                        }
                        fun sample(ptsUs: Long, releaseNs: Long): app.grandvisor.scene.VideoScene {
                            fence.codecFrame(format, layout.atlasWidth, layout.atlasHeight,
                                ptsUs, releaseNs, releaseNs - 1L)
                            val latch = releaseNs + 100L
                            val drawn = requireNotNull(fence.boundSceneForSample(
                                surface, incumbent, releaseNs, latch, true))
                            assertTrue(fence.recordSubmission(surface, current.generation, latch, current.sourceRevision))
                            return drawn
                        }
                        assertEquals(incumbent, sample(boundary.presentationTimeUs - 40_000L, 6_000L))
                        assertSame(current, fence.submittedDescriptor())
                        assertEquals(target, sample(boundary.presentationTimeUs, 8_000L))
                        assertSame(next, fence.submittedDescriptor())
                        assertEquals(programmeClock, sourcePlayer.clockAnchor())
                        engine.recordAlignedMediaGroup(successorGroup, mediaGroup(init, 3))
                        val refill = requireNotNull(engine.outputWindow(successorGroup))
                        val (prefix, suffix) = refill.fragments.partition { it.sequenceNumber < 2L }
                        prefix.forEach { it.zero() }
                        sourcePlayer.publish(refill.copy(fragments = suffix), pssh)
                        val reader = sourcePlayer.dataSourceFactory().createDataSource()
                        val read = ByteArray(programmeBytes.size)
                        try {
                            reader.open(androidx.media3.datasource.DataSpec(Uri.parse("https://example.test/segment-1.m4s")))
                            var offset = 0
                            while (offset < read.size) {
                                val count = reader.read(read, offset, read.size - offset)
                                assertTrue(count > 0)
                                offset += count
                            }
                            assertArrayEquals(programmeBytes, read)
                        } finally { reader.close() }
                        engine.recordAlignedMediaGroup(successorGroup, mediaGroup(init, 4))
                        sourcePlayer.publish(requireNotNull(engine.outputWindow(successorGroup)), pssh)
                        val expired = sourcePlayer.dataSourceFactory().createDataSource()
                        try {
                            assertThrows(java.io.IOException::class.java) {
                                expired.open(androidx.media3.datasource.DataSpec(Uri.parse("https://example.test/segment-1.m4s")))
                            }
                        } finally { expired.close() }
                    } finally {
                        // The successful publication owns the successor buffers.
                        sourcePlayer.release()
                        produced.zero()
                    }
                } finally {
                    sourcePlayer.release()
                    engine.clearSelection(successorGroup, discardInitialization = true)
                }
            } finally { window.zero() }
        } finally { engine.clearSelection(reservedGroup, discardInitialization = true) }
        engine.selectFeeds(group,labels,fullPictures=true)
        try {
            labels.forEach{ install(it,init) }
            capture(init,1)
            assertEquals(engine.status(group),1L,engine.latestOutputVersion(group))
            val before=requireNotNull(engine.outputWindow(group))
            assertEquals(1L, before.publicationVersion)
            val next=init.copyOf().also { it[findType(it,"tenc")+12]=0x2a }
            install(labels.first(),next)
            assertThrows(Exception::class.java) { capture(next,2) }
            assertEquals(1L,engine.latestOutputVersion(group))
            val retained=requireNotNull(engine.outputWindow(group))
            assertEquals(before.publicationVersion, retained.publicationVersion)
            assertArrayEquals(before.initializationSegment,retained.initializationSegment)
            assertArrayEquals(before.fragments.single().mediaFragment,retained.fragments.single().mediaFragment)
            retained.zero()
            before.zero()
            install(labels.last(),next)
            capture(next,2)
            assertEquals(2L,engine.latestOutputVersion(group))
            val changed=next.copyOf().also { it[findType(it,"pssh")+8]=0x15 }
            install(labels.first(),changed)
            capture(changed,3)
            assertEquals(3L,engine.latestOutputVersion(group))
            val latest=requireNotNull(engine.outputWindow(group))
            assertEquals(3L, latest.publicationVersion)
            assertEquals(3L,latest.fragments.single().sequenceNumber)
            ProtectedHevcCmafInitSegmentWriter.requireProtectedSignallingPreserved(
                changed,latest.initializationSegment,"rotated synthetic metadata")
            latest.zero()
            val four=mediaGroup(changed,4)
            // Invalidate a fully selected snapshot on its worker. A stale
            // group must never advance the output or either source cursor.
            var invalidated=false
            assertThrows(kotlinx.coroutines.CancellationException::class.java) {
                engine.recordAlignedMediaGroup(group,four) {
                    if(!invalidated && !Thread.holdsLock(engine)) {
                        invalidated=true
                        install(labels.first(),changed)
                    }
                    true
                }
            }
            assertTrue(invalidated)
            assertEquals(3L,engine.latestOutputVersion(group))
            // Media3's observer delivers each camera independently.
            for ((index,item) in four.withIndex()) {
                engine.recordCmafResponse(group,item.label,item.bytes,item.report)
                assertEquals(engine.status(group),3L+index,engine.latestOutputVersion(group))
            }
        } finally { engine.clearSelection(group,discardInitialization=true) }
    }

    @Test fun protectedFragmentCopiesThreeSamplesOnlyOnceIntoExactMdatOrder() {
        val directory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("CI must generate real HEVC fixtures", !directory.isNullOrBlank())
        val source = File(directory!!, "source_tiled_2x2.hevc")
        assumeTrue("Generated source fixture missing", source.isFile)
        val nals = HevcBitstream.splitAnnexB(source.readBytes())
        val vps = nals.single { it.type == 32 }.bytes
        val sps = nals.single { it.type == 33 }.bytes
        val pps = nals.single { it.type == 34 }.bytes
        val v = HevcParameterSets.parseVps(vps)
        val s = HevcParameterSets.parseSps(sps)
        val p = HevcParameterSets.parsePps(pps, s)
        val params = HevcOutputParameterSetWriter.generate(vps, sps, pps,
            HevcOutputParameterSetWriter.Request(
                v.vpsId, s.spsId, p.ppsId, s.width, s.height,
                requireNotNull(p.tileColumnWidthsInCtbs),
                requireNotNull(p.tileRowHeightsInCtbs),
                requireNotNull(p.loopFilterAcrossTiles), 25
            )
        )
        val init = ProtectedHevcCmafInitSegmentWriter.rewrite(
            protectInit(HevcClearCmafInitSegmentWriter.write(
                HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, params)), "hev1"), params)
        val nal = nals.first { it.type in 16..21 }.bytes
        require(nal.size > 16)
        val sampleBytes = u32(nal.size) + nal
        val samples = (1..3).map { id ->
            val iv = ByteArray(16) { id.toByte() }
            ProtectedHevcCmafFragmentWriter.Sample(
                sampleBytes = sampleBytes.copyOf(),
                subsampleRanges = listOf(
                    CmafBoxInspector.SubsampleEncryptionRange(sampleBytes.size - 16, 16L)),
                perSampleIvBytes = iv,
                perSampleIvIdentity = ProtectedValueFingerprint.fromBytes("iv", iv),
                durationTicks = 3_600L, sampleFlags = 0x02000000L,
                compositionOffsetTicks = 0L,
            )
        }
        val styp = box("styp", ascii("msdh") + u32(0))
        val request = ProtectedHevcCmafFragmentWriter.Request(
            trackId = 7L, baseDecodeTimeTicks = 900_000L,
            sequenceNumber = 1L, perSampleIvSize = 16,
            samples = samples, stypBox = styp,
        )
        var checks = 0
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            ProtectedHevcCmafFragmentWriter.writeOwned(init, request, isCurrent = { ++checks < 8 })
        }
        val fragment = ProtectedHevcCmafFragmentWriter.write(init, request)
        val expectedPayload = samples.fold(ByteArray(0)) { bytes, sample ->
            bytes + sample.sampleBytes
        }
        assertArrayEquals(styp, fragment.copyOfRange(0, styp.size))
        assertArrayEquals(expectedPayload, fragment.copyOfRange(
            fragment.size - expectedPayload.size, fragment.size
        ))
        val inspected = CmafBoxInspector.inspect(fragment, CmafBoxInspector.inspect(init))
        assertTrue(inspected.errors.toString(), inspected.errors.isEmpty())
        val media = inspected.fragments.single()
        assertEquals(3, media.sampleCount)
        assertEquals(3, media.sampleEncryptionMetadata.size)
        assertEquals(samples.map { it.subsampleRanges },
            media.sampleEncryptionMetadata.map { it.subsampleRanges })
    }

    @Test fun pitwallCastEncryptedAudioCencRetainsItsOwnDefaultKid() {
        // Pitwall Cast audio reuses the same MPD protection helper. A strict video-only
        // requirement would break the encrypted soun/enca representation.
        val tenc = box("tenc", byteArrayOf(0, 0, 0, 0, 0, 1, 16) +
            ByteArray(16) { 35.toByte() })
        val sinf = box("sinf",
            box("frma", ascii("mp4a")) +
            box("schm", byteArrayOf(0, 0, 0, 0) + ascii("cenc") + u32(0x00010000)) +
            box("schi", tenc))
        val audioEntry = box("enca", ByteArray(28) + sinf)
        val stsd = box("stsd", byteArrayOf(0, 0, 0, 0) + u32(1) + audioEntry)
        val tkhd = box("tkhd",
            byteArrayOf(0, 0, 0, 7) + u32(0) + u32(0) + u32(7) + u32(0) + ByteArray(60))
        val mdhd = box("mdhd",
            byteArrayOf(0, 0, 0, 0) + u32(0) + u32(0) +
            u32(90_000) + u32(0) + ByteArray(4))
        val hdlr = box("hdlr", byteArrayOf(0, 0, 0, 0) + u32(0) +
            ascii("soun") + ByteArray(12))
        val trak = box("trak", tkhd + box("mdia", mdhd + hdlr +
            box("minf", box("stbl", stsd))))
        val trex = box("trex", byteArrayOf(0, 0, 0, 0) +
            u32(7) + u32(1) + u32(0) + u32(0) + u32(0))
        val init = box("ftyp", ascii("iso6") + u32(0) + ascii("iso6cmfc")) +
            box("moov", trak + box("mvex", trex))
        val inspected = CmafBoxInspector.inspect(init)
        assertTrue(inspected.errors.toString(), inspected.errors.isEmpty())
        assertTrue(inspected.initializationSegmentPresent)
        assertEquals("soun", inspected.tracks.single().handler)
        assertEquals("cenc", inspected.tracks.single().protectionScheme)
        val uuid = "edef8ba979d64acea3c827dcd51d21ed"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val pssh = box("pssh", byteArrayOf(0, 0, 0, 0) + uuid + u32(0))
        val xml = ProtectedHevcComposedDashPackageBuilder.protectionXml(
            init, pssh, "cenc"
        )
        assertTrue(xml.contains("value=\"cenc\""))
        assertTrue(xml.contains(
            "cenc:default_KID=\"23232323-2323-2323-2323-232323232323\""))
        assertTrue(xml.contains("urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"))
    }


    @Test fun protectedRollingSceneMapsFourCameraCropsIntoWidescreenWindows() {
        val directory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
        assumeTrue("Generated HEVC fixture is required", !directory.isNullOrBlank())
        val file = File(directory!!, "source_tiled_2x2.hevc")
        assumeTrue("Generated HEVC fixture is missing", file.isFile)
        val nals = HevcBitstream.splitAnnexB(file.readBytes())
        val vps = nals.first { it.type == 32 }.bytes
        val sps = nals.first { it.type == 33 }.bytes
        val pps = nals.first { it.type == 34 }.bytes
        val v = HevcParameterSets.parseVps(vps)
        val s = HevcParameterSets.parseSps(sps)
        val p = HevcParameterSets.parsePps(pps, s)
        val config = HevcOutputParameterSetWriter.generate(
            vps, sps, pps, HevcOutputParameterSetWriter.Request(
                v.vpsId, s.spsId, p.ppsId, s.width, s.height,
                requireNotNull(p.tileColumnWidthsInCtbs),
                requireNotNull(p.tileRowHeightsInCtbs),
                requireNotNull(p.loopFilterAcrossTiles), 25
            ))
        val clear = HevcClearCmafInitSegmentWriter.write(
            HevcClearCmafInitSegmentWriter.Request(7L, 90_000L, config))
        val protected = ProtectedHevcCmafInitSegmentWriter.rewrite(
            protectInit(clear, "hev1"), config)
        val track = CmafBoxInspector.inspect(protected).tracks.single()
        val atlasWidth = requireNotNull(track.width)
        val atlasHeight = requireNotNull(track.height)
        val w = atlasWidth / 2
        val h = atlasHeight / 2
        val rects = listOf(
            HevcMixedArchiveAtlasPlan.SourceRect(0, 0, w, h),
            HevcMixedArchiveAtlasPlan.SourceRect(w, 0, w, h),
            HevcMixedArchiveAtlasPlan.SourceRect(0, h, w, h),
            HevcMixedArchiveAtlasPlan.SourceRect(w, h, w, h)
        )
        val initial = ProtectedHevcLiveComposition.OutputWindow(
            initializationSegment = protected,
            fragments = listOf(ProtectedHevcLiveComposition.OutputFragment(
                sequenceNumber = 1L, mediaFragment = byteArrayOf(),
                timescale = 90_000L, baseDecodeTimeTicks = 0L,
                durationTicks = 518_400L, sampleCount = 288,
                width = atlasWidth, height = atlasHeight,
                alignmentOffsetsMillis = emptyMap()
            )),
            sourceGeometry = ProtectedHevcLiveComposition.SourceGeometry(
                w, h, w, h, 2, 2, rects
            )
        )
        val mixed = ProtectedHevcSceneGeometry.fromWindow(initial, 4)
        assertEquals(50.0, mixed.frameRate, 0.001)
        assertEquals(rects, mixed.geometry.mixedSourceRects)
        val windows = listOf(
            app.grandvisor.scene.VideoWindow(1, 0, 0f, 0f, 1240f, 1080f, 1f),
            app.grandvisor.scene.VideoWindow(2, 1, 1240f, 0f, 300f, 360f, 2f),
            app.grandvisor.scene.VideoWindow(3, 2, 1240f, 360f, 300f, 360f, 3f),
            app.grandvisor.scene.VideoWindow(4, 3, 1240f, 720f, 300f, 360f, 4f)
        )
        val scene = app.grandvisor.scene.VideoScene(
            1920f, 1080f, mixed.atlasWidth, mixed.atlasHeight,
            4, windows, mixed.geometry.atlasColumns, w, h, w, h,
            rects.map { app.grandvisor.scene.VideoSourceRect(it.x, it.y, it.width, it.height) },
            mixed.frameRate
        )
        val quads = scene.quads()
        assertEquals(4, quads.size)
        assertEquals(windows.map { it.id }, quads.map { it.id })
        assertTrue(quads.map { it.texture.toList() }.distinct().size == 4)
        // With equal-quality source tiles, the placement is instead derived
        // from the verified output PPS and remains one-window-per-source.
        val equal = ProtectedHevcSceneGeometry.fromWindow(initial.copy(sourceGeometry = null), 4)
        assertEquals(4, equal.geometry.mixedSourceRects.size)
        assertEquals(2, equal.geometry.atlasColumns)
        assertEquals(50.0, equal.frameRate, 0.001)

        val validator = ProtectedHevcSceneGeometry.RollingValidation(4)
        val admitted = validator.inspect(initial, clear = false)
        val later = initial.copy(initializationSegment = initial.initializationSegment.copyOf(),
            fragments = listOf(initial.fragments.single().copy(sequenceNumber = 2L, baseDecodeTimeTicks = 518_400L)))
        assertSame(admitted, validator.inspect(later, clear = false))
        assertThrows(IllegalArgumentException::class.java) { validator.inspect(later, clear = true) }
        val changedRate = later.copy(fragments = listOf(later.fragments.single().copy(sampleCount = 144)))
        val slower = validator.inspect(changedRate, clear = false)
        assertNotSame(admitted, slower)
        assertEquals(25.0, slower.frameRate, 0.001)
        val changedMapping = changedRate.copy(sourceGeometry = null)
        assertNotSame(slower, validator.inspect(changedMapping, clear = false))
        val invalidInit = later.copy(initializationSegment = ByteArray(later.initializationSegment.size))
        assertThrows(IllegalArgumentException::class.java) { validator.inspect(invalidInit, clear = false) }
        later.zero()
        initial.zero()
    }

    @Test fun protectedDecoderAdmissionUsesTheCodedPictureAndActualSecurityMode() {
        val layout = ProtectedHevcSceneGeometry.Layout(3840, 2160,
            ProtectedHevcLiveComposition.SourceGeometry(960, 1088, 960, 1080, 4, 2),
            50.0, codedWidth = 3840, codedHeight = 2176)
        val secure = layout.decoderRequirements(clearOutput = false, softwareDrm = false)
        assertEquals(ProtectedHevcSceneGeometry.DecoderRequirements(3840, 2176, 50.0, true), secure)
        assertTrue(secure != layout.copy(codedHeight = 2160).decoderRequirements(false, false))
        assertEquals(secure.copy(secure = false), layout.decoderRequirements(true, false))
        assertEquals(secure.copy(secure = false), layout.decoderRequirements(false, true))
    }

    @Test fun protectedSceneRejectsUnknownOrInvalidAtlasMapping() {
        assertThrows(IllegalArgumentException::class.java) {
            ProtectedHevcSceneGeometry.fromWindow(
                ProtectedHevcLiveComposition.OutputWindow(
                    ByteArray(0), emptyList()), 4)
        }
    }

    private fun drmBoxes(): ByteArray =
        box("moov", box("sinf", box("schi", box("tenc",
            byteArrayOf(1, 0, 0, 0, 0, 0x19, 1, 16) + ByteArray(16) { 17.toByte() })))) +
            box("pssh", ByteArray(24))

    private fun protectInit(clear: ByteArray, originalFormat: String, tencVersion: Int = 1): ByteArray {
        require(tencVersion in 0..1)
        val stsdType = findType(clear, "stsd")
        val entryStart = stsdType + 12
        val entrySize = readU32(clear, entryStart)
        val end = entryStart + entrySize
        require(end <= clear.size)
        val tenc = box("tenc", byteArrayOf(tencVersion.toByte(), 0, 0, 0, 0) +
            (if (tencVersion == 1) byteArrayOf(0x19) else byteArrayOf()) +
            byteArrayOf(1, 16) + ByteArray(16) { 35.toByte() })
        val sinf = box("sinf",
            box("frma", ascii(originalFormat)) +
                box("schm", byteArrayOf(0, 0, 0, 0) + ascii("cbcs") + u32(0x00010000)) +
                box("schi", tenc))
        val altered = clear.copyOfRange(0, end) + sinf + clear.copyOfRange(end, clear.size)
        ascii("encv").copyInto(altered, entryStart + 4)
        writeU32(altered, entryStart, entrySize + sinf.size)
        listOf("moov", "trak", "mdia", "minf", "stbl", "stsd").forEach { name ->
            val boxStart = findType(clear, name) - 4
            writeU32(altered, boxStart, readU32(clear, boxStart) + sinf.size)
        }
        // Synthetic DRM metadata only: no credentials, keys or protected media.
        return altered + box("pssh", byteArrayOf(0, 0, 0, 0) + ByteArray(16) + u32(0))
    }

    private fun findType(data: ByteArray, name: String): Int {
        val needle = ascii(name)
        for (i in 4..(data.size - needle.size)) {
            if (needle.indices.all { data[i + it] == needle[it] }) return i
        }
        throw IllegalArgumentException("Missing synthetic box type " + name)
    }
    private fun box(type: String, body: ByteArray) = u32(body.size + 8) + ascii(type) + body
    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)
    private fun u32(i: Int) = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(i).array()
    private fun readU32(bytes: ByteArray, offset: Int) =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).int
    private fun writeU32(bytes: ByteArray, offset: Int, value: Int) {
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.BIG_ENDIAN).putInt(value)
    }
}

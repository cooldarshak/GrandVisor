package app.grandvisor.tiled

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class AvcPhasedTransportAndroidTest {
    private fun verifySplitHeader(original: ByteArray) {
        // Preserve the encoded pictures, PCR and PTS. Split the first video
        // PES header across a counter increment and retransmit its prefix.
        fun byte(at: Int) = original[at].toInt() and 255
        fun pid(at: Int) = ((byte(at + 1) and 31) shl 8) or byte(at + 2)
        fun payload(at: Int) = at + 4 + if (byte(at + 3) and 32 != 0) byte(at + 4) + 1 else 0
        val start = (original.indices step 188).first { at ->
            val p = payload(at)
            byte(at + 1) and 64 != 0 && p + 9 < at + 188 &&
                byte(p) == 0 && byte(p + 1) == 0 && byte(p + 2) == 1 && byte(p + 3) in 224..239
        }
        val p = payload(start)
        val prefix = original.copyOfRange(start, start + 188)
        prefix[3] = (byte(start + 3) or 32).toByte()
        prefix[4] = 179.toByte()
        if (p <= start + 5) prefix[5] = 0
        prefix.fill(0xff.toByte(), maxOf(6, p - start), 184)
        original.copyInto(prefix, 184, p, p + 4)
        val rest = original.copyOfRange(start, original.size)
        rest[1] = (byte(start + 1) and 0xbf).toByte()
        rest[3] = (byte(start + 3) or 32).toByte()
        rest[4] = (p - start - 1).toByte()
        rest[5] = 0
        rest.fill(0xff.toByte(), 6, p - start + 4)
        for (at in start until original.size step 188) {
            if (pid(at) != pid(start)) continue
            val i = at - start + 3
            rest[i] = ((rest[i].toInt() and 0xf0) or ((byte(at + 3) + 1) and 15)).toByte()
        }
        val clock = ByteArray(188) { 0xff.toByte() }.apply {
            this[0] = 0x47
            this[1] = (pid(start) shr 8).toByte()
            this[2] = pid(start).toByte()
            this[3] = (0x20 or (byte(start + 3) and 15)).toByte()
            this[4] = 7
            this[5] = 0x10
            fill(0, 6, 12)
        }
        val unused = ByteArray(188) { -1 }.apply {
            this[0] = 0x47
            this[1] = 0x1f
            this[3] = 0x30
        }
        val split = original.copyOfRange(0, start) + prefix + prefix + clock +
            unused + clock.copyOf().apply { fill(0, 12) } + rest
        val expected = AvcLegacyTsDemux.read(original, 50) { true }
        val actual = AvcLegacyTsDemux.read(split, 50) { true }
        assertEquals(50, actual.samples.size)
        assertEquals(expected.samples, actual.samples)
        val end = expected.samples.last().let { it.offset + it.size }
        assertTrue(expected.storage.copyOf(end).contentEquals(actual.storage.copyOf(end)))
        assertEquals(expected.firstAudioPtsUs, actual.firstAudioPtsUs)
    }

    @Test fun keepsStaggeredPicturesAndRetiresOnlyAfterTheNextOriginalIdr() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val staging = ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(2))
        for ((fps, count, duration) in listOf(Triple("30", 60, 2_000_000L),
            Triple("2997", 60, 2_002_000L), Triple("60", 120, 2_000_000L),
            Triple("23976", 48, 2_002_000L), Triple("5994", 120, 2_002_000L))) {
            val body = assets.open("clock-$fps.ts").use { it.readBytes() }
            val opened = AvcTransportInput.open(body, duration) { true }
            opened.source.use { source ->
                val lane = AvcArchiveSamples.Lane(1, source, 0, 0L)
                val (start, wire) = AvcArchiveSamples.read(listOf(lane), { true }, staging, duration)
                val budget = 96L * 1024 * 1024
                val written = NativeAvcSequence.packDirect(wire, wire.limit(), 500L, start, budget)
                assertTrue("pack $fps code $written", written > 32)
                wire.limit(written)
                val batch = AvcSequenceDecoder.unpack(wire, 500L, start, budget, 640, 360, independent = true)
                assertEquals(count, batch.framesPerLane)
                assertEquals(duration, batch.nextRaceUs)
                assertEquals(opened.relativePtsInDecodeOrder.toList(), batch.packets.map { it.output.raceUs })
            }
        }
        // Independently demux six seconds at each observed Main Profile
        // resolution. Check B-frame reordering against FFprobe in decode
        // order, before the smaller fixtures exercise cross-camera packing.
        val variants = listOf(Triple(1920, 1080, ""), Triple(960, 540, ""),
            Triple(1920, 1080, "-untagged"), Triple(960, 540, "-untagged"), Triple(960, 540, "-matrix"),
            Triple(1920, 1080, "-nri1"), Triple(960, 540, "-nri1"))
        for ((width, height, suffix) in variants) {
            val times = assets.open("transport-$height$suffix.pts").bufferedReader().useLines { lines ->
                lines.map { it.toLong() }.toList()
            }
            val body = assets.open("transport-$height$suffix.ts").use { it.readBytes() }
            val trace = AvcTransportTrace(0, "id=1 camera=3 segment=42")
            val opened = AvcTransportInput.open(body, 6_000_000L, trace) { true }
            opened.source.use { source ->
                val line = trace.record(body, 6_000_000L, null)
                assertTrue(line.startsWith("AVC_TS_V1 "))
                assertTrue(line.contains(" result=PLANNED "))
                assertTrue(line.contains(" frames=300 "))
                assertTrue(line.contains(" sps=0000") && line.contains(" pps=0000"))
                assertEquals(300, line.substringAfter(" table=").split(',').size)
                assertTrue(line.length < 64 * 1024)
                val format = source.getTrackFormat(0)
                assertEquals(suffix.isNotEmpty(), opened.inferredColour)
                assertTrue(AvcArchiveSamples.Lane(1, source, 0, 0L).hasLimitedBt709(format))
                assertEquals(width, format.getInteger(android.media.MediaFormat.KEY_WIDTH))
                assertEquals(height, format.getInteger(android.media.MediaFormat.KEY_HEIGHT))
                assertEquals(20_000L, opened.plan.cadenceUs)
                val gop = if (suffix == "-nri1") {
                    assertTrue(Regex(" sps=0000(?:00)?0127").containsMatchIn(line))
                    assertTrue(Regex(" pps=0000(?:00)?0128").containsMatchIn(line))
                    100
                } else 50
                assertEquals(List(300 / gop) { gop }, opened.plan.groups.map { it.frames })
                assertEquals(300, times.size)
                assertEquals(times, opened.relativePtsInDecodeOrder.map { it + opened.firstPtsUs })
            }
        }
        verifySplitHeader(assets.open("phase-0-0.ts").use { it.readBytes() })
        val sizes = listOf(352 to 288, 640 to 360)
        val choices = sizes.mapIndexed { camera, size ->
            val name = "phase-$camera.m3u8"
            val playlist = assets.open(name).use { body ->
                HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/$name"), body) as HlsMediaPlaylist
            }
            AvcHlsSegments.Choice(camera, playlist, size)
        }
        val reads = java.util.Collections.synchronizedList(mutableListOf<String>())
        val reader = CmafHttpReader {
            ByteArrayDataSource { uri ->
                val name = requireNotNull(uri.lastPathSegment)
                reads.add(name)
                assets.open(name).use { it.readBytes() }
            }
        }
        val detachedBudget = 96L * 1024 * 1024
        val inputBudget = 4L * 1024 * 1024
        val scratch = ByteBuffer.allocateDirect(AvcArchiveSamples.stagingBytes(2))
        val probed = mutableListOf<Pair<Int, Long>>()
        val submitted = mutableListOf<Pair<Int, Long>>()
        var network = 1
        var nextToken = 0L

        fun pack(group: AvcSequenceDecoder.IndependentGroup, records: MutableList<Pair<Int, Long>>) {
            val (start, wire) = AvcArchiveSamples.read(listOf(group.lane), { true }, scratch,
                independentEndUs = group.verifiedEndUs)
            val packed = NativeAvcSequence.packDirect(wire, wire.limit(), nextToken, start, detachedBudget)
            assertTrue(packed > 32)
            assertEquals(0x47565031, wire.getInt(0)) // GVP1
            assertEquals(50, wire.getInt(12))
            assertEquals(group.verifiedEndUs, wire.getLong(24))
            records.add(group.lane.camera to start)
            nextToken += 50
        }

        // Six seconds at 50 Hz is 300 samples per camera. Only the current
        // phased window enters the bounded Rust packet, never the full parent.
        val longChoices = sizes.mapIndexed { camera, size ->
            val name = "long-phase-$camera.m3u8"
            val playlist = assets.open(name).use {
                HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/$name"), it) as HlsMediaPlaylist
            }
            AvcHlsSegments.Choice(camera, playlist, size)
        }
        AvcPhasedTransport(reader, longChoices, 0, inputBudget, { network }, { true }).use { transport ->
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { transport.preload(2_500_000L) }
            val expired = transport.prepare(2_000_000L, 6_000_000L)
            transport.abandonPrepared(expired)
            kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { transport.preload(2_500_000L, 1) }
            assertEquals(4, reads.size)
            val window = transport.prepare(2_500_000L, 6_000_000L)
            assertEquals(100, window.programmePts.size)
            assertEquals(4_500_000L, window.nextProgrammeUs)
            assertTrue(window.lanes.all { it.size == 150 })
            assertEquals(100, requireNotNull(AvcPhasedRows.plan(0, window.programmePts,
                window.lanes, detachedBudget)).rows.size)
            val proofs = mutableListOf<Pair<Int, Long>>()
            transport.probeGroups(window) { pack(it, proofs) }
            assertEquals(6, proofs.size)
            assertEquals(4, reads.size)
            val packed = transport.groups(window, requireSeparateProbe = false).map {
                AvcSequenceDecoder.packIndependent(it, scratch, 1920, 1080, detachedBudget,
                    inputBudget, { true }, cpu = null)
            }.toList()
            transport.finish(window)
            assertEquals(proofs, packed.map { it.batch.packets.first().output.camera to it.startUs })
            assertTrue(packed.all { it.bytes > 0 && it.batch.packets.first().token == 0L })
            assertEquals(4, reads.size)
        }
        reads.clear()
        nextToken = 0L

        val plans = mutableListOf<List<AvcFrameQueue.PhaseRow>>()
        AvcPhasedTransport(reader, choices, 0, inputBudget, { network }, { true }).use { transport ->
            fun complete(window: AvcPhasedTransport.Window) {
                val plan = requireNotNull(AvcPhasedRows.plan(0, window.programmePts, window.lanes, detachedBudget))
                plans.add(plan.rows)
                transport.probeGroups(window) { pack(it, probed) }
                transport.groups(window).forEach { pack(it, submitted) }
                transport.finish(window)
                assertEquals(probed, submitted)
            }

            val first = transport.prepare(1L, 1_060_000L)
            assertEquals(20_000L, first.startUs)
            assertEquals(1_000_000L, first.nextProgrammeUs)
            assertEquals(49, first.programmePts.size)
            assertEquals(listOf(AvcSequenceDecoder.Output(987_000L, 1, 640, 360)), first.carry)
            complete(first)

            val second = transport.prepare(first.nextProgrammeUs, 1_060_000L)
            assertEquals(listOf(1_000_000L), second.programmePts)
            val retained = requireNotNull(second.lanes[1].find { it.stamp == first.carry.single() })
            assertEquals(1_007_000L, retained.endUs)
            complete(second)
            assertEquals(first.carry.single(), plans[1].single().shown[1])

            val third = transport.prepare(second.nextProgrammeUs, 1_060_000L)
            assertEquals(listOf(1_020_000L, 1_040_000L), third.programmePts)
            assertTrue(third.carry.isEmpty())
            complete(third)
            assertEquals(listOf(1_007_000L, 1_027_000L), plans.last().map { it.shown[1].raceUs })
            assertEquals(listOf(1 to 7_000L, 0 to 0L, 0 to 1_000_000L, 1 to 1_007_000L), submitted)
            assertEquals(6, reads.size)
            assertEquals(List(3) { group -> List(2) { camera -> "phase-$group-$camera.ts" } }.flatten().toSet(),
                reads.toSet())

            network++
            assertFalse(transport.isCurrent())
            assertTrue(runCatching { transport.prepare(third.nextProgrammeUs, 1_100_000L) }.isFailure)
            assertEquals(6, reads.size)
        }

        AvcPhasedTransport(reader, choices, 0, inputBudget, { network }, { true }).use { transport ->
            val failure = runCatching { transport.prepare(2_020_000L, 2_050_000L) }.exceptionOrNull()
            assertTrue(failure is AvcPhasedTransport.TerminalWindow)
            assertEquals(6, reads.size)
        }

        AvcPhasedTransport(reader, choices, 0, inputBudget, { network }, { true }).use { transport ->
            val discarded = transport.prepare(1L, 1_060_000L)
            val initialProofs = mutableListOf<Pair<Int, Long>>()
            transport.probeGroups(discarded) { pack(it, initialProofs) }
            transport.abandonPrepared(discarded)

            val rebased = transport.prepare(101_000L, 1_060_000L)
            assertEquals(120_000L, rebased.startUs)
            assertEquals(2, rebased.newGroupCount)
            transport.probeGroups(rebased) { error("Tried to repeat a verified rebased group") }
            val initialGroups = mutableListOf<Pair<Int, Long>>()
            assertEquals(10, reads.size)
            var successor: AvcPhasedTransport.Window? = null
            val groups = transport.groups(rebased) {
                check(successor == null)
                // Hand storage ownership forward while the old generator still
                // holds its final yield. Its next resume must not read the
                // retired programme parent or finish the new pending window.
                successor = transport.prepare(rebased.nextProgrammeUs, 1_060_000L)
            }.iterator()
            while (groups.hasNext()) {
                val group = groups.next()
                pack(group, initialGroups)
                requireNotNull(group.onSamplesCopied).invoke()
            }
            assertEquals(initialProofs, initialGroups)
            assertEquals(1, requireNotNull(successor).newGroupCount)
            assertEquals(11, reads.size)
        }
    }
}

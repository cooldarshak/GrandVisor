package app.grandvisor.tiled

import java.io.File

/** Reference composer on exactly the clear synthetic input and cell mapping used by Rust.
 * Host-only; never linked into the Android runtime. */
fun main(args: Array<String>) {
    if (args.size == 2 && args[0] == "planner") {
        compareMixedPlanner(File(args[1]))
        return
    }
    require(args.size == 8) { "inputs output case feeds columns rows mixed fps" }
    val input = File(args[0])
    val out = File(args[1])
    val name = args[2]
    val count = args[3].toInt()
    val cols = args[4].toInt()
    val rows = args[5].toInt()
    val mixed = args[6].toBooleanStrict()
    val fps = args[7].toInt()
    require(count in 3..8 && cols in 1..4 && rows in 1..4 && fps in listOf(25, 50))
    require(!mixed || (cols >= 2 && rows >= 2))
    val cells = ArrayList<HevcTizenGridComposer.CellSelection>()
    var next = if (mixed) 1 else 0
    for (y in 0 until rows) for (x in 0 until cols) {
        val primary = mixed && x < 2 && y < 2
        cells += HevcTizenGridComposer.CellSelection(
            if (primary) 0 else (next++).coerceAtMost(count - 1),
            if (primary) y * 2 + x else 0, x, y)
    }
    require(next >= count)
    val native = File(input.parentFile.parentFile, "native")
    val inits = List(count) { File(input, "feed-$it-init.mp4").readBytes() }
    val writerCells = if (!mixed) {
        val mapped = HevcUniformArchiveLayout.cells(HevcArchiveAtlasPlan(cols, rows), count, 1, 1)
        check(mapped == cells) { "Production uniform mapping differs from independent fixture" }
        if (name == "three_compact") {
            val sources = inits.map {
                val cfg = CmafBoxInspector.inspect(it).tracks.single().hevcConfiguration!!
                HevcMixedArchiveAtlasPlan.Source(cfg.vps.single(), cfg.sps.single(), cfg.pps.single())
            }
            val w = sources.first().sps.width
            val h = sources.first().sps.height
            check(HevcUniformArchiveLayout.candidate(sources, 2*w, 3*h) { false } == null)
            val candidate = checkNotNull(HevcUniformArchiveLayout.candidate(sources, 2*w, 3*h) { true })
            check(candidate.atlas == HevcArchiveAtlasPlan(cols, rows) && candidate.cells == mapped)
            println("M75_PRODUCTION_UNIFORM case=$name grid=${cols}x$rows independent_admission=true")
            candidate.cells
        } else mapped
    } else cells
    var previousInit: ByteArray? = null
    val nativeInit = File(native, "$name-init.mp4").readBytes()
    val nativeReport = CmafBoxInspector.inspect(nativeInit)
    val nativeSps = nativeReport.tracks.single().hevcConfiguration!!.sps.single()
    for (gop in 0..1) {
        val feeds = inits.mapIndexed { i, init ->
            HevcClearCmafGridComposer.Feed(init,
                listOf(File(input, "feed-$i-fragment-$gop.m4s").readBytes()), "synthetic-$i")
        }
        val result = HevcClearCmafGridComposer.compose(HevcClearCmafGridComposer.Request(
            feeds, HevcOutputGridDimensions(cols, rows), writerCells,
            outputTrackId = 9, firstOutputSequenceNumber = gop + 1L, frameRateNumerator = fps))
        check(result.sampleCount == 12 && result.fragmentCount == 1)
        check(result.codedWidth == nativeSps.width && result.codedHeight == nativeSps.height)
        check(result.displayWidth == nativeSps.displayWidth && result.displayHeight == nativeSps.displayHeight)
        val init = result.initializationSegment
        previousInit?.let { check(it.contentEquals(init)) { "reference init differs across independent GOPs" } }
        previousInit = init
        val media = result.mediaFragments.single()
        val referenceReport = CmafBoxInspector.inspect(init)
        val actual = CmafBoxInspector.inspect(media, referenceReport).fragments.single()
        val expected = CmafBoxInspector.inspect(
            File(native, "$name-fragment-$gop.m4s").readBytes(), nativeReport).fragments.single()
        check(actual.baseDecodeTimeTicks == expected.baseDecodeTimeTicks)
        check(actual.sampleCount == expected.sampleCount)
        check(actual.sampleTimings.map { it.copy(sampleSizeBytes = null) } ==
            expected.sampleTimings.map { it.copy(sampleSizeBytes = null) }) {
            "reference/native sample timing or flags mismatch case=$name gop=$gop"
        }
        File(out, "$name-init.mp4").writeBytes(init)
        File(out, "$name-fragment-$gop.m4s").writeBytes(media)
        println("M75_JVM_REFERENCE case=$name gop=$gop samples=${actual.sampleCount} bytes=${media.size}")
    }
    File(out, "$name.mp4").outputStream().use { stream ->
        stream.write(requireNotNull(previousInit))
        for (gop in 0..1) File(out, "$name-fragment-$gop.m4s").inputStream().use { it.copyTo(stream) }
    }
}

/** Planner-only metadata trials, not media composition. A second primary is
 * represented by the same parsed primary SPS/PPS, with independent feed slots. */
private fun compareMixedPlanner(input: File) {
    val sources = (0 until 8).map { i ->
        val cfg = CmafBoxInspector.inspect(File(input, "feed-$i-init.mp4").readBytes())
            .tracks.single().hevcConfiguration!!
        HevcMixedArchiveAtlasPlan.Source(cfg.vps.single(), cfg.sps.single(), cfg.pps.single())
    }
    val small = sources[1].sps
    val maxW = small.width * 4
    val maxH = small.height * 4
    check(sources[0].sps.width == small.width * 2 && sources[0].sps.height == small.height * 2)
    val profiles = listOf("four" to sources.take(4), "six" to sources.take(6),
        "eight_one_primary" to sources, "eight_two_primary" to (sources.take(7) + sources[0]))
    var compared = 0
    for ((name, profile) in profiles) {
        val legacy = profile.map { LegacyMixedAtlasPlan.Source(it.vps, it.sps, it.pps) }
        val baseline = checkNotNull(LegacyMixedAtlasPlan.choose(legacy, maxW, maxH))
        val predicates = listOf<Pair<String, (Int, Int) -> Boolean>>(
            "allow" to { _, _ -> true },
            "reject_baseline" to { w, h -> w != baseline.codedWidth || h != baseline.codedHeight },
            "reject_all" to { _, _ -> false })
        for ((mode, eligible) in predicates) {
            val before = LegacyMixedAtlasPlan.choose(legacy, maxW, maxH, eligible)
            val after = HevcMixedArchiveAtlasPlan.choose(profile, maxW, maxH, outputEligible = eligible)
            check((before == null) == (after == null)) { "$name/$mode: route changed" }
            if (before != null && after != null) {
                check(before.grid == after.grid && before.cells == after.cells &&
                    before.codedWidth == after.codedWidth && before.codedHeight == after.codedHeight &&
                    before.sourceRects.map { listOf(it.x, it.y, it.width, it.height) } ==
                    after.sourceRects.map { listOf(it.x, it.y, it.width, it.height) }) {
                    "$name/$mode: dimensions or source mapping changed"
                }
                check(after.evaluatedShapes <= before.evaluatedShapes)
                if (mode == "allow") {
                    val tileArea = small.width.toLong() * small.height
                    val expectedCells = when (name) {
                        "four" -> 8
                        "six" -> 9
                        "eight_one_primary" -> 12
                        else -> 16
                    }
                    check(after.rectangleLowerBoundPixels == expectedCells * tileArea)
                    check(after.codedWidth.toLong() * after.codedHeight == after.rectangleLowerBoundPixels)
                    check(after.smallestAreaProven)
                }
                println("M75_MIXED_PLANNER case=$name mode=$mode coded=${after.codedWidth}x${after.codedHeight} legacy_shapes=${before.evaluatedShapes} shapes=${after.evaluatedShapes} nodes=${after.searchNodes} legacy_limited=${before.searchBudgetLimited} limited=${after.searchBudgetLimited} same_mapping=true")
            } else {
                println("M75_MIXED_PLANNER case=$name mode=$mode same_rejection=true")
            }
            compared++
        }
    }
    check(compared == 12)
}

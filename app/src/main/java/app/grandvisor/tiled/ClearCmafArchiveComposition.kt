package app.grandvisor.tiled

/** Runtime adapter for genuinely clear HEVC CMAF. Protected tracks remain rejected by the composer. */
internal class ClearCmafArchiveComposition(
    private val fullPictures: Boolean = false,
    private val nativeContext: android.content.Context? = null,
    private val nativeRequested: () -> Boolean = { false },
    private val nativeClear: NativeClearArchiveBridge = NativeClearArchiveBridge(requireNativeOutput = nativeContext != null),
) {
    private var configured = false
    private val routeChanges = BoundedChangeLog()
    internal var lastRoute: NativeStitchingSelection.Decision =
        NativeStitchingSelection.resolve(false, NativeStitchingSelection.Path.CLEAR_CANDIDATE)
        private set

    private fun reportRoute(requested: Boolean, actual: String, reason: String) {
        lastRoute = NativeStitchingSelection.Decision(requested,
            when (actual) {
                "RUST" -> NativeStitchingSelection.Route.RUST
                "NONE" -> NativeStitchingSelection.Route.NOT_PUBLISHED
                else -> NativeStitchingSelection.Route.JVM
            },
            reason)
        val evidence = "GB_CLEAR_ROLLING requested=${if (requested) "RUST" else "JVM"} " +
            "actual=$actual reason=$reason"
        if (routeChanges.shouldLog(evidence, android.os.SystemClock.elapsedRealtime()))
            android.util.Log.i("GrandVisorSingleDecoder", evidence)
    }
    private var geometry: ProtectedHevcLiveComposition.SourceGeometry? = null
    private var initialization: ByteArray? = null
    private val history = mutableListOf<ProtectedHevcLiveComposition.OutputFragment>()
    private var sequence = 1L
    private var firstSequence = 1L
    private var sequenceAvailable = true

    @Synchronized internal fun seedIsolatedSuccessor(nextSequence: Long): Boolean {
        if (!sequenceAvailable || nextSequence !in 1L..0xffff_ffffL) return false
        sequenceAvailable = false
        firstSequence = nextSequence
        sequence = nextSequence
        return true
    }

    private val sourceHistory = mutableMapOf<String, MutableList<ByteArray>>()
    var status: String = "WAITING_FOR_CLEAR_CMAF"
        private set

    internal data class LayoutKey(val profiles: List<List<String>>, val rate: Pair<Int, Int>, val fullPictures: Boolean)
    internal data class LayoutPlan(
        val geometry: ProtectedHevcLiveComposition.SourceGeometry?,
        val grid: HevcOutputGridDimensions,
        val cells: List<HevcTizenGridComposer.CellSelection>,
        val columns: Int,
        val rows: Int,
    )
    internal class SuccessorLayout(val key: LayoutKey, val plan: LayoutPlan)
    private class LayoutSource(val key: LayoutKey, val sets: List<HevcMixedArchiveAtlasPlan.Source>) {
        val retry = RollingLayoutRetry()
    }
    @Volatile private var layoutSource: LayoutSource? = null
    @Volatile private var nextLayout: Pair<LayoutSource, SuccessorLayout>? = null
    private var offeredLayout: SuccessorLayout? = null

    fun hasLayoutSource() = layoutSource != null

    private fun needsSuccessor(source: LayoutSource): Boolean =
        source.sets.size in 2..7 && nextLayout?.first !== source

    fun canPrebuildSuccessorLayout(): Boolean =
        layoutSource?.let { needsSuccessor(it) && it.retry.canStart() } == true

    fun prebuildSuccessorLayout() {
        val current = layoutSource ?: return
        if (!needsSuccessor(current) || !current.retry.start()) return
        val donor = current.sets.indexOfLast { it.sps.displayHeight == 540 }.takeIf { it >= 0 }
            ?: current.sets.lastIndex
        val sets = current.sets + current.sets[donor]
        val key = current.key.copy(profiles = current.key.profiles + listOf(current.key.profiles[donor]))
        val plan = try { planLayout(sets, key.rate) } catch (_: RuntimeException) { return }
        if (layoutSource === current) nextLayout = current to SuccessorLayout(key, plan)
    }

    fun successorLayout(): SuccessorLayout? = nextLayout?.takeIf { it.first === layoutSource }?.second

    fun offerSuccessorLayout(prepared: SuccessorLayout) {
        offeredLayout = prepared
    }

    /** transferSource is only used by the HLS capture owner, which relinquishes
     * each exact source array before its cancellation/finally cleanup. */
    fun compose(feeds: List<HevcClearCmafGridComposer.Feed>,
                isCurrent: () -> Boolean = { true }, transferSource: ((Int) -> Unit)? = null) {
        synchronized(this) { sequenceAvailable = false }
        fun checkCurrent() {
            if (!isCurrent()) throw kotlinx.coroutines.CancellationException("Clear rolling capture superseded")
        }
        checkCurrent()
        require(transferSource == null || feeds.all { it.mediaFragments.size == 1 })
        // The capture owner inspected each exact immutable initialization and
        // completed body as it arrived. Reusing the proof saves a serial second
        // inspection after the slowest lane. All other callers inspect here.
        val reports = feeds.map { feed ->
            val init = feed.validatedInitialization?.takeIf { transferSource != null }
                ?: CmafBoxInspector.inspect(feed.initializationSegment)
            require(init.initializationSegmentPresent && init.errors.isEmpty() &&
                init.tracks.size == 1 && !init.tracks.single().encrypted)
            init
        }
        fun inspect(index: Int, bytes: ByteArray): HevcClearCmafGridComposer.InspectedMedia {
            val original = feeds[index]
            val init = reports[index]
            val staged = original.inspectedMedia?.singleOrNull()
            if (transferSource != null && original.mediaFragments.singleOrNull() === bytes && staged != null) {
                // Fails closed on an init from another rendition or a replaced body.
                staged.reportFor(bytes, init)
                return staged
            }
            return HevcClearCmafGridComposer.InspectedMedia.inspect(bytes, init)
        }
        val source = reports.first()
        val track = source.tracks.single { it.handler == "vide" }
        require(!track.encrypted) { "Clear runtime rejects encrypted source tracks" }
        val firstInspected = inspect(0, feeds.first().mediaFragments.first())
        val fragment = firstInspected.reportFor(feeds.first().mediaFragments.first(),source).also {
            require(it.errors.isEmpty())
        }.fragments.single()
        val timescale = requireNotNull(track.timescale)
        val sampleDuration = fragment.sampleTimings.map { requireNotNull(it.durationTicks) }.distinct().single()
        val (frameRateNumerator, frameRateDenominator) = reducePositiveHevcFrameRate(timescale, sampleDuration)
        val rate = frameRateNumerator to frameRateDenominator
        val configs = reports.map { requireNotNull(it.tracks.single().hevcConfiguration) }
        val sourceSets = configs.map { config ->
            HevcMixedArchiveAtlasPlan.Source(config.vps.single(), config.sps.single(), config.pps.single())
        }
        // The atlas can crop, repeat or repack tiles. Only the selected source SPS
        // describes the actual rendition for a per-camera quality retry.
        val sourceSizes = feeds.indices.associate { i ->
            val sps = sourceSets[i].sps
            feeds[i].label to (sps.displayWidth to sps.displayHeight)
        }
        require(sourceSizes.size == feeds.size) { "Clear rolling source labels must be unique" }
        val layoutKey = LayoutKey(configs.map { it.parameterSetFingerprints }, rate, fullPictures)
            .takeIf { key -> key.profiles.all { it.isNotEmpty() } }
        val staged = offeredLayout?.takeIf { it.key == layoutKey }
        offeredLayout = null
        val plan = staged?.plan ?: planLayout(sourceSets, rate)
        val independentlyDecodable = fragment.sampleTimings.first().sampleFlags?.let { (it and 0x00010000L) == 0L } == true
        val previous = if (independentlyDecodable) 0 else sourceHistory[feeds.first().label]?.size ?: 0
        require(previous < 3) { "Clear HLS archive did not provide a random-access picture within the bounded source window" }
        val composingFeeds = feeds.map { feed ->
            feed.copy(mediaFragments = (if (independentlyDecodable) emptyList() else sourceHistory[feed.label].orEmpty()) + feed.mediaFragments,
                inspectedMedia = null, validatedInitialization = null)
        }
        val request = HevcClearCmafGridComposer.Request(
            composingFeeds, plan.grid, plan.cells,
            firstOutputSequenceNumber = sequence - previous,
            frameRateNumerator = frameRateNumerator, frameRateDenominator = frameRateDenominator
        )
        val productionNative = nativeContext != null
        val requested = productionNative || nativeRequested()
        if (requested != configured) {
            configured = requested
            if (requested && nativeContext != null) nativeClear.enable(nativeContext)
            else nativeClear.disable(if (requested) "NO_DEVICE_BUDGET_CONTEXT" else "USER_DISABLED", requested)
        }
        val expectedInit = initialization
        val windowCount = request.feeds.first().mediaFragments.size
        val eligible = (independentlyDecodable && previous == 0 || previous > 0) &&
            windowCount in 1..NativeClearArchiveJob.MAX_WINDOW &&
            request.feeds.all { it.mediaFragments.size == windowCount } && (productionNative || expectedInit != null)
        val produced = if (requested && nativeClear.candidate && eligible) {
            val validated = request.copy(feeds = request.feeds.mapIndexed { index, feed ->
                val init = reports[index]
                feed.copy(validatedInitialization = init,
                    inspectedMedia = feed.mediaFragments.map { bytes ->
                        if (index == 0 && bytes === feeds.first().mediaFragments.first()) firstInspected
                        else inspect(index, bytes)
                    })
            })
            if (productionNative) nativeClear.composeProduction(validated, expectedInit, foreground = true,
                timeoutMs = 5_000L, retainNativeArchiveMedia = windowCount == 1)
            else nativeClear.compose(validated, expectedInit, foreground = true,
                timeoutMs = 5_000L, retainNativeArchiveMedia = false) {
                    check(!productionNative) { "JVM reference stitching is not permitted in production" }
                    HevcClearCmafGridComposer.compose(validated)
                }
        } else {
            if (productionNative) {
                reportRoute(true, "NONE", "CLEAR_WINDOW_UNANCHORED_OR_OUTSIDE_NATIVE_BOUND")
                throw java.io.IOException("Rust rolling composition unavailable: unanchored or oversized window")
            }
            // Explicit legacy/test callers retain independent reference delivery.
            if (requested && nativeClear.candidate && expectedInit != null && !eligible)
                nativeClear.invalidateForSeek()
            reportRoute(requested, "JVM", when {
                !requested -> "USER_DISABLED"
                nativeContext == null -> "NO_DEVICE_BUDGET_CONTEXT"
                !nativeClear.candidate -> nativeClear.decision.reason
                expectedInit == null -> "INITIAL_REFERENCE_PENDING"
                else -> "CLEAR_WINDOW_UNANCHORED_OR_OUTSIDE_NATIVE_BOUND"
            })
            NativeClearArchiveBridge.Produced(HevcClearCmafGridComposer.compose(request))
        }
        val output = produced.output
        var published = false
        val newOwned = mutableListOf<HeapFragmentLease>()
        val nativeFragment = produced.nativeMedia
        try {
        checkCurrent()
        check(!productionNative || produced.nativeEpoch != null) { "Production rolling clear output must be native" }
        val initReport = produced.verifiedInitialization ?: CmafBoxInspector.inspect(output.initializationSegment)
        require(initReport.errors.isEmpty())
        val outputTrack = initReport.tracks.single()
        output.mediaFragments.take(previous).forEach { it.fill(0) }
        val newFragments = if (nativeFragment != null) {
            check(previous == 0 && windowCount == 1 && output.mediaFragments.isEmpty())
            val metadata = produced.verifiedFragments?.single() ?: nativeFragment.inspect(initReport).also {
                require(it.errors.isEmpty())
            }.fragments.single()
            listOf(ProtectedHevcLiveComposition.OutputFragment(sequence, ByteArray(0), timescale,
                requireNotNull(metadata.baseDecodeTimeTicks), requireNotNull(metadata.totalDurationTicks), metadata.sampleCount,
                requireNotNull(outputTrack.width), requireNotNull(outputTrack.height), feeds.associate { it.label to 0L },
                nativeMedia = nativeFragment, sourceSizes = sourceSizes))
        } else output.mediaFragments.drop(previous).mapIndexed { index, bytes ->
            checkCurrent()
            val metadata = produced.verifiedFragments?.get(previous + index) ?: CmafBoxInspector.inspect(bytes, initReport).also {
                require(it.errors.isEmpty())
            }.fragments.single()
            val retained = HeapFragmentLease.take(bytes).also { newOwned += it }
            ProtectedHevcLiveComposition.OutputFragment(sequence + index, ByteArray(0), timescale,
                requireNotNull(metadata.baseDecodeTimeTicks), requireNotNull(metadata.totalDurationTicks), metadata.sampleCount,
                requireNotNull(outputTrack.width), requireNotNull(outputTrack.height), feeds.associate { it.label to 0L },
                sharedHeapMedia = retained, sourceSizes = sourceSizes)
        }
            history.lastOrNull()?.let { previous ->
                require(previous.baseDecodeTimeTicks + previous.durationTicks == newFragments.first().baseDecodeTimeTicks) {
                    "Clear archive output is not decode-time contiguous"
                }
                require(initialization!!.contentEquals(output.initializationSegment)) { "Clear archive initialization changed" }
            }
            val evictions = ProtectedOutputHistoryPolicy.evictions(history.map { it.size } + newFragments.map { it.size })
            nativeClear.publish(produced.nativeEpoch) {
                checkCurrent()
                if (initialization == null) initialization = output.initializationSegment.copyOf()
                geometry = plan.geometry
                if (layoutKey != null && layoutSource?.key != layoutKey && nativeContext != null)
                    layoutSource = LayoutSource(layoutKey, sourceSets)
                history += newFragments
                feeds.forEachIndexed { index, feed ->
                    val stored = sourceHistory.getOrPut(feed.label) { mutableListOf() }
                    if (independentlyDecodable) { stored.forEach { it.fill(0) }; stored.clear() }
                    if (transferSource == null) stored += feed.mediaFragments.map { it.copyOf() }
                    else {
                        stored.add(feed.mediaFragments.single())
                        transferSource(index)
                    }
                }
                app.grandvisor.MediaMemoryAccounting.process.record(this,
                    app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE,
                    sourceHistory.values.sumOf { fragments -> fragments.sumOf { it.size.toLong() } })
                sequence += newFragments.size
                repeat(evictions) { history.removeAt(0).zero() }
                status = "CLEAR_HEVC_CMAF_COMPOSED_NOT_YET_PLAYED; layout=${plan.columns}x${plan.rows}"
            }
            published = true
            if (staged != null && app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanS",
                "A7_ROLLING_PREBUILD result=ADOPTED scope=CLEAR_GEOMETRY feeds=${feeds.size}")
            if (requested && eligible)
                reportRoute(requested, if (produced.nativeEpoch != null) "RUST" else "JVM",
                    if (produced.nativeEpoch != null) "VALIDATED_CLEAR_ROLLING" else nativeClear.decision.reason)
        } finally {
            output.initializationSegment.fill(0)
            if (!published) {
                try { nativeFragment?.close() }
                finally { newOwned.forEach { it.close() }; output.mediaFragments.forEach { it.fill(0) } }
            }
        }
    }

    private fun planLayout(sourceSets: List<HevcMixedArchiveAtlasPlan.Source>, rate: Pair<Int, Int>): LayoutPlan {
        val sps = sourceSets.first().sps
        val pps = sourceSets.first().pps
        val sourceCellHeight = if (pps.tilesEnabled) {
            minOf(sps.height, requireNotNull(pps.tileRowHeightsInCtbs).first() * sps.ctbSize)
        } else sps.height
        // A partial bottom CTB cannot become an interior row without changing CABAC data.
        // Keep those feeds in one row; genuinely full source tiles can use the 2x2 grid.
        val mixed = if (fullPictures && sourceSets.any { it.sps.width != sps.width || it.sps.height != sps.height ||
                it.pps.tileColumnWidthsInCtbs != pps.tileColumnWidthsInCtbs ||
                it.pps.tileRowHeightsInCtbs != pps.tileRowHeightsInCtbs }) {
            requireNotNull(HevcMixedArchiveAtlasPlan.choose(sourceSets,4096,HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) { w,h ->
                HevcArchiveDecoderCapability.supportsClearAtlas(w,h,rate.first.toDouble() / rate.second)
            }) { "Rolling clear sources have incompatible mixed atlas geometry" }
        } else null
        val atlas = if (fullPictures && mixed == null) requireNotNull(HevcArchiveAtlasPlan.choose(sourceSets.size, sps.width, sps.height, 4096, 2160)) {
            "Complete clear source pictures exceed the HD TV atlas limit"
        } else null
        val sourceColumns = if (pps.tilesEnabled) pps.numTileColumns else 1
        val sourceRows = if (pps.tilesEnabled) pps.numTileRows else 1
        val columns = mixed?.grid?.columns?.coerceAtMost(sourceSets.size) ?: atlas?.columns ?: if (sourceSets.size == 4 && sourceCellHeight % sps.ctbSize == 0) 2 else sourceSets.size
        val rows = mixed?.grid?.rows ?: atlas?.rows ?: sourceSets.size / columns
        val geometry = if (fullPictures) {
            val sourceSps = sourceSets.map { it.sps }
            val rects = mixed?.sourceRects ?: if (sourceSps.any { it.displayWidth != sps.displayWidth || it.displayHeight != sps.displayHeight ||
                    it.conformanceWindowLeft != 0 || it.conformanceWindowTop != 0 }) {
                sourceSps.mapIndexed { i, actual ->
                    HevcMixedArchiveAtlasPlan.visibleRect((i % columns) * sps.width, (i / columns) * sps.height, actual)
                }
            } else emptyList()
            ProtectedHevcLiveComposition.SourceGeometry(sps.width, sps.height,
                sps.displayWidth, sps.displayHeight, columns, rows, rects)
        } else null
        val grid = mixed?.grid ?: HevcOutputGridDimensions(columns * (if (fullPictures) sourceColumns else 1), rows * (if (fullPictures) sourceRows else 1))
        val cells = mixed?.cells ?: if (fullPictures) (0 until columns * rows).flatMap { slot ->
                (0 until sourceRows).flatMap { y -> (0 until sourceColumns).map { x ->
                    HevcTizenGridComposer.CellSelection(minOf(slot, sourceSets.lastIndex), y * sourceColumns + x,
                        (slot % columns) * sourceColumns + x, (slot / columns) * sourceRows + y)
                } }
            } else sourceSets.indices.map { HevcTizenGridComposer.CellSelection(it, 0, it % columns, it / columns) }
        return LayoutPlan(geometry, grid, cells, columns, rows)
    }

    fun outputTiming(): CmafWindowTiming? = CmafWindowTiming.from(history)

    fun hasOutput(): Boolean = initialization != null && history.isNotEmpty()

    fun latestOutputVersion(): Long? = if (hasOutput()) sequence - firstSequence else null

    fun outputWindow(shareNative: Boolean = false): ProtectedHevcLiveComposition.OutputWindow? = initialization?.let {
        val init = it.copyOf()
        val retained = ArrayList<ProtectedHevcLiveComposition.OutputFragment>(history.size)
        try {
            history.forEach { fragment -> retained += if (shareNative) fragment.detached() else fragment.legacyDetached() }
            val version = retained.lastOrNull()?.let { fragment -> fragment.sequenceNumber - firstSequence + 1L }
            ProtectedHevcLiveComposition.OutputWindow(init, retained, geometry, version)
        } catch (failure: Throwable) {
            init.fill(0); retained.forEach { fragment -> fragment.zero() }; throw failure
        }
    }

    fun reset() {
        nativeClear.close()
        layoutSource = null
        nextLayout = null
        offeredLayout = null
        initialization?.fill(0); initialization = null; geometry = null
        history.forEach { it.zero() }; history.clear()
        sourceHistory.values.forEach { fragments -> fragments.forEach { it.fill(0) } }; sourceHistory.clear()
        app.grandvisor.MediaMemoryAccounting.process.record(this, app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE, 0)
        synchronized(this) {
            sequenceAvailable = false
            sequence = 1L
            firstSequence = 1L
        }
        status = "WAITING_FOR_CLEAR_CMAF"
    }
}

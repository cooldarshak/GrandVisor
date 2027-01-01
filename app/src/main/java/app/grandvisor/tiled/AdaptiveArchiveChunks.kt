package app.grandvisor.tiled

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.dash.BaseUrlExclusionList
import androidx.media3.exoplayer.dash.DashChunkSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.dash.PlayerEmsgHandler
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.source.chunk.BaseMediaChunk
import androidx.media3.exoplayer.source.chunk.Chunk
import androidx.media3.exoplayer.source.chunk.ChunkHolder
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.CmcdConfiguration
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoaderErrorThrower

/**
 * The DASH period, ChunkSampleStream and audio children live for the entire
 * replay. Each layout owns its own MPD and extractor, so Media3 emits the new
 * Format and codec initialization before delivering the first new picture.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AdaptiveArchiveChunks(private val graph: HevcArchiveVodSession) : DashChunkSource.Factory {
    override fun createDashChunkSource(
        errors: LoaderErrorThrower, manifest: DashManifest, exclusions: BaseUrlExclusionList,
        period: Int, sets: IntArray, selection: ExoTrackSelection, type: Int, offset: Long,
        events: Boolean, captions: List<Format>, emsg: PlayerEmsgHandler.PlayerTrackEmsgHandler?,
        listener: TransferListener?, player: PlayerId, cmcd: CmcdConfiguration?,
    ): DashChunkSource {
        check(type == C.TRACK_TYPE_VIDEO && !manifest.dynamic && sets.size == 1 && selection.length() == 1)
        fun chunks(session: HevcArchiveVodSession): DashChunkSource {
            val mpd = if (session === graph) manifest else checkNotNull(session.preparedStaticManifest())
            val representation = mpd.getPeriod(period).adaptationSets[sets.single()].representations.single()
            val track = FixedTrackSelection(TrackGroup(representation.format), 0)
            return DefaultDashChunkSource.Factory(session.videoChunkDataSource(graph)).createDashChunkSource(
                errors, mpd, exclusions, period, sets, track, type, offset, events, captions, emsg, listener, player, cmcd)
        }
        val initial = graph.localVideoSplice.active() ?: graph
        return object : DashChunkSource {
            private var probedIndex = -1L
            private var active = initial
            private var current = chunks(initial)
            private fun refreshCuts(queue: List<MediaChunk>) {
                val expected=graph.observedQueue()
                // At 1.92 s per chunk the previous tail-only view lost the
                // nearest IDR once the queue exceeded 46.08 s. Inspect the live
                // Media3 queue without copying it. Only timestamps escape.
                // A whole-parent discard needs a retained predecessor, just like
                // an internal cut. Keep the evidence separate from continuations.
                val parents = ArrayList<Long>()
                val cuts = ArchiveCameraChange.completedCuts(queue) {
                    if (it.isLoadCompleted && (it as? ArchiveGopChunk)?.internal != true)
                        parents.add(it.startTimeUs)
                    (it as? ArchiveGopChunk)?.takeIf { part -> part.internal && part.isLoadCompleted }?.startTimeUs
                }
                // A completed prefix also proves the exact next continuation.
                // A prepared replacement may claim it before the old tail has
                // downloaded. claimBoundary still requires that same prefix.
                val loading = queue.lastOrNull() as? ArchiveGopChunk
                val tail = if (loading != null && !loading.isLoadCompleted)
                    (queue.getOrNull(queue.size-2) as? ArchiveGopChunk)?.takeIf {
                        ArchiveCameraChange.completedContinuation(it.chunkIndex, it.endTimeUs, it.isLoadCompleted,
                            it.part.last, loading.chunkIndex, loading.startTimeUs)
                    } else loading
                if (tail != null && tail.isLoadCompleted && !tail.part.last) cuts.add(tail.endTimeUs)
                graph.publishQueue(expected,parents,cuts)
            }

            override fun updateManifest(newManifest: DashManifest, newPeriodIndex: Int) {
                check(!newManifest.dynamic && newPeriodIndex == period)
            }

            override fun updateTrackSelection(trackSelection: ExoTrackSelection) {
                check(trackSelection.length() == 1)
            }

            override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) =
                current.getAdjustedSeekPositionUs(positionUs, seekParameters)

            private fun currentEntry(cut: ArchiveVideoSplice.Spec<HevcArchiveVodSession>, positionUs: Long): Boolean {
                if (cut.entryTransfer == null) return cut.source.cameraEntryCurrent(cut)
                val readUs = graph.rendererReadUs
                return readUs >= 0L && positionUs in 0L until cut.startUs &&
                    ArchiveCameraChange.unread(cut.startUs, readUs) && cut.source.cameraEntryCurrent(cut)
            }

            private fun discardSpec(positionUs: Long) = graph.localVideoSplice.discardSpec { cut ->
                currentEntry(cut, positionUs) &&
                    (cut.progressiveEpoch == null || cut.source.hasPreparedProgressiveCut(cut, positionUs))
            }

            override fun shouldCancelLoad(playbackPositionUs: Long, loadingChunk: Chunk,
                queue: List<MediaChunk>): Boolean {
                if (loadingChunk is ArchiveGopChunk && queue.lastOrNull()===loadingChunk &&
                    loadingChunk.internal && !loadingChunk.isLoadCompleted &&
                    loadingChunk.startTimeUs !in graph.queuedCutsUs) refreshCuts(queue)
                // ChunkSampleStream checks that no renderer has read the loading
                // chunk before asking us. Stop only the exact obsolete tail.
                // The preceding chunk stays queued, so getNextChunk can claim
                // the prepared IDR without waiting for an unused download.
                val boundary = discardSpec(playbackPositionUs)?.group
                // Index loads own no samples, but occupy the same serial loader as
                // a video chunk. In #1234 the read of 180 blocked a cut in 176.
                // Yield once, only for a still-future cut with its prefix present.
                if (boundary != null && loadingChunk is ArchiveIndexLoad &&
                    queue.lastOrNull()?.nextChunkIndex == loadingChunk.index &&
                    graph.localVideoSplice.yieldIndexLoad(boundary, loadingChunk.index,
                        getPreferredQueueSize(playbackPositionUs, queue) in 1 until queue.size)) return true
                if (boundary != null && loadingChunk is MediaChunk &&
                    queue.size >= 2 && queue.last() === loadingChunk &&
                    loadingChunk.chunkIndex >= boundary.toLong() &&
                    queue[queue.lastIndex-1].nextChunkIndex == loadingChunk.chunkIndex &&
                    loadingChunk.startTimeUs > playbackPositionUs && !loadingChunk.isLoadCompleted) {
                    // All GOPs share the parent's chunkIndex. A load of GOP 2
                    // is not an exact match for a whole-parent switch. Require
                    // the actual cut and its prefix, even for the loading tail.
                    // Media3 can ask for the same tail again before trimming.
                    val first = getPreferredQueueSize(playbackPositionUs, queue)
                    if (first in 1..queue.lastIndex &&
                        (first..queue.lastIndex).all { queue[it-1].nextChunkIndex == queue[it].chunkIndex } &&
                        graph.localVideoSplice.yieldLaterLoad(boundary)) return true
                }
                return current.shouldCancelLoad(playbackPositionUs, loadingChunk, queue)
            }

            override fun getPreferredQueueSize(positionUs: Long, queue: List<MediaChunk>): Int {
                // The player can trim an old layout while the network buffer
                // is full. No subsequent download is needed to prove eviction.
                queue.firstOrNull()?.let { graph.localVideoSplice.observeQueueHead(active, it.chunkIndex, it.startTimeUs) }
                val plan = discardSpec(positionUs) ?: return queue.size
                val number = plan.group
                // The queue can change after the last getNextChunk callback.
                // Keep the same renderer-side proof while reevaluating a cut.
                refreshCuts(queue)
                val cut = plan.startUs.takeIf { plan.internalCut }
                val first = queue.indexOfFirst { it.chunkIndex == number.toLong() &&
                    if (cut == null) (it as? ArchiveGopChunk)?.internal != true else it.startTimeUs == cut }
                // A renderer can read ahead. ChunkSampleStream checks its actual
                // read index again before discarding anything.
                if (first <= 0) return queue.size
                val prefix = queue[first - 1]
                val replacement = queue[first]
                return if (replacement.startTimeUs == plan.startUs && replacement.startTimeUs > positionUs &&
                    ArchiveCameraChange.retainsQueuePrefix(prefix.isLoadCompleted, prefix.endTimeUs,
                        plan.startUs, prefix.nextChunkIndex, replacement.chunkIndex) &&
                    discardSpec(positionUs) === plan) first else queue.size
            }

            override fun getNextChunk(info: LoadingInfo, loadUs: Long, queue: List<MediaChunk>, out: ChunkHolder) {
                if (!graph.localVideoSplice.allowsLoad()) {
                    out.clear()
                    return
                }
                refreshCuts(queue)
                queue.firstOrNull()?.let { graph.localVideoSplice.observeQueueHead(active, it.chunkIndex, it.startTimeUs) }
                val continuation = (queue.lastOrNull() as? ArchiveGopChunk)?.takeUnless { it.part.last }?.endTimeUs
                val index = queue.lastOrNull()?.nextChunkIndex ?: graph.segmentAt(loadUs).toLong()
                if (index in 0L until graph.segmentCount.toLong()) {
                    val indexedHead = (queue.firstOrNull() as? ArchiveGopChunk)
                        ?.takeIf { it.isLoadCompleted }?.startTimeUs
                    val candidate = graph.localVideoSplice.claimBoundary(index.toInt(), continuation, indexedHead) { cut ->
                        if (!currentEntry(cut, info.playbackPositionUs)) false
                        else if (cut.progressiveEpoch == null) !cut.source.usesProgressiveParentResource(cut.group)
                        else queue.lastOrNull()?.let { it.isLoadCompleted && it.endTimeUs == cut.startUs } == true &&
                            graph.rendererReadUs >= 0L && ArchiveCameraChange.unread(cut.startUs, graph.rendererReadUs) &&
                            cut.source.hasPreparedProgressiveCut(cut, info.playbackPositionUs)
                    }
                    if (candidate != null) {
                        val replacement = chunks(candidate)
                        current.release()
                        probedIndex = -1L
                        if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                            "CAMERA_QUEUE_CLAIM group=$index internalUs=$continuation")
                        if (active !== candidate) {
                            active.retireVideoPrefetch()
                            // Optional cache bookkeeping must never abort a claimed reader.
                            try {
                                active.retainRemovedInputs(candidate,index.toInt())
                                active.releaseClaimedVideo(graph,candidate,index.toInt())
                            }
                            catch (failure: Exception) {
                                android.util.Log.w("GrandVisorSingleDecoder",
                                    "CAMERA_RETAIN_SKIPPED reason=${failure.javaClass.simpleName}")
                            }
                        }
                        active = candidate
                        current = replacement
                    }
                }
                current.getNextChunk(info, loadUs, queue, out)
                if (!graph.localVideoSplice.allowsLoad()) { out.clear(); return }
                val media = out.chunk as? BaseMediaChunk ?: return
                if (media.nextChunkIndex != media.chunkIndex + 1) return
                if (media.clippedEndTimeUs != C.TIME_UNSET) return
                // A progressive parent has its own verified fragment
                // header layout. Do not open an index probe or split that
                // resource into ordinary GOP byte ranges.
                if (active.usesProgressiveParentResource(media.chunkIndex.toInt())) return
                val parts = active.pieces(media.chunkIndex.toInt())
                val clipped = media.clippedStartTimeUs > media.startTimeUs
                // A seek can issue the first load before its producer has
                // published the index. Open the exact demanded parent once on
                // the same loader, then choose the piece without a second
                // network transfer. Require prior evidence of GOP support.
                if (parts.isEmpty() && continuation == null && probedIndex != media.chunkIndex &&
                    graph.localVideoSplice.discardFrom() == null &&
                    (if (clipped) queue.isEmpty() && active.hasIndexedGops()
                    else queue.isNotEmpty() && (queue.last() is ArchiveGopChunk || active.hasIndexedGops()))) {
                    probedIndex = media.chunkIndex
                    out.chunk = ArchiveIndexLoad(active.videoChunkDataSource(graph).createDataSource(),media)
                    return
                }
                if (clipped) {
                    // A seek into a prepared parent used to hide all its later
                    // IDRs. Start at the proven closed GOP containing the seek,
                    // keep the delegate's exact clip and expose only continuations
                    // after this prefix loads. Never split an unknown parent or
                    // substitute a different interval on an existing queue.
                    if (queue.isEmpty() && parts.firstOrNull()?.startUs == media.startTimeUs &&
                        parts.lastOrNull()?.endUs == media.endTimeUs) {
                        val clip = media.clippedStartTimeUs
                        val prefix = parts.singleOrNull { clip >= it.startUs && clip < it.endUs }
                        if (prefix != null) out.chunk = ArchiveGopChunk(media, prefix)
                    }
                    return
                }
                val part = parts.firstOrNull { it.startUs == (continuation ?: media.startTimeUs) }
                if (part != null && parts.last().endUs == media.endTimeUs)
                    out.chunk = ArchiveGopChunk(media,part)
                else if (continuation != null) {
                    // Never append a parent from its beginning after a prefix.
                    out.clear()
                    invalidContinuation = true
                }
            }

            override fun onChunkLoadCompleted(chunk: Chunk) {
                if (chunk !is ArchiveIndexLoad) current.onChunkLoadCompleted(chunk)
            }

            private var invalidContinuation = false
            override fun maybeThrowError() {
                if (invalidContinuation) throw java.io.IOException("Lost archive GOP continuation")
                if (!graph.localVideoSplice.allowsLoad()) throw java.io.IOException("Archive video graph retired")
                current.maybeThrowError()
            }
            override fun onChunkLoadError(chunk: Chunk, cancelable: Boolean,
                error: LoadErrorHandlingPolicy.LoadErrorInfo, policy: LoadErrorHandlingPolicy) =
                chunk !is ArchiveIndexLoad && current.onChunkLoadError(chunk, cancelable, error, policy)

            override fun release() {
                graph.invalidateCameraQueue()
                graph.localVideoSplice.invalidateQueueEvidence()
                current.release()
            }
        }
    }
}

/** Keep DASH numbering, extractor state, format and retry offset. A nonfinal
 * piece asks the delegate for the same parent on the next load. Each piece
 * gets its own SampleQueue write index so only an unread tail can be removed. */
@UnstableApi
internal class ArchiveGopChunk(private val parent: BaseMediaChunk, val part: ArchiveGop) :
    BaseMediaChunk(androidx.media3.datasource.ByteArrayDataSource(byteArrayOf(0)), parent.dataSpec,
        requireNotNull(parent.trackFormat), parent.trackSelectionReason, parent.trackSelectionData,
        part.startUs, part.endUs, parent.clippedStartTimeUs, parent.clippedEndTimeUs, parent.chunkIndex) {
    val internal get() = part.startUs != parent.startTimeUs
    override fun getNextChunkIndex() = if (part.last) parent.nextChunkIndex else parent.chunkIndex
    override fun isLoadCompleted() = parent.isLoadCompleted
    override fun cancelLoad() = parent.cancelLoad()
    override fun load() {
        parent.init(output)
        // ContainerMediaChunk performs synchronous DataSource reads on the loader thread.
        loading.set(part)
        try { parent.load() } finally { loading.remove() }
    }
    companion object { val loading = ThreadLocal<ArchiveGop>() }
}

/** No sample queue or renderer ownership. ResourceDataSource.open obtains the
 * same immutable cached parent the media load will read. Zero bytes consumed
 * means this cannot record delivery or free that parent as already played. */
@UnstableApi
private class ArchiveIndexLoad(source: androidx.media3.datasource.DataSource, parent: BaseMediaChunk) :
    Chunk(source, parent.dataSpec, C.DATA_TYPE_MEDIA_INITIALIZATION, parent.trackFormat,
        parent.trackSelectionReason, parent.trackSelectionData, parent.startTimeUs, parent.endTimeUs, null) {
    val index = parent.chunkIndex
    @Volatile private var cancelled = false
    override fun cancelLoad() { cancelled = true }
    override fun load() {
        if (cancelled) return
        try { dataSource.open(dataSpec) } finally { dataSource.close() }
    }
}

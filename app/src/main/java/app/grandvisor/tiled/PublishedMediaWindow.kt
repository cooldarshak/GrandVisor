package app.grandvisor.tiled

/** A timing hint only. Capture must still validate the access point, encryption
 * period, sample alignment and session. Never a seek or a licence to show a feed. */
internal data class PublishedMediaWindow(val firstMs: Long, val endMs: Long) {
    companion object {
        fun lead(displayedMs: Long, windows: List<PublishedMediaWindow>, reserveMs: Long): Long {
            if (windows.isEmpty() || displayedMs <= 0 || reserveMs < 0 ||
                windows.any { it.firstMs <= 0 || displayedMs !in it.firstMs until it.endMs }) return 0
            return (windows.minOf { it.endMs } - displayedMs - reserveMs).coerceAtLeast(0L)
        }

        fun hls(playlist: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist): PublishedMediaWindow? {
            if (!playlist.hasProgramDateTime || playlist.hasEndTag) return null
            val end = playlist.segments.lastOrNull() ?: return null
            if (end.hasGapTag || end.durationUs <= 0) return null
            val first = playlist.segments.asReversed().takeWhile {
                !it.hasGapTag && it.relativeDiscontinuitySequence == end.relativeDiscontinuitySequence
            }.last()
            return PublishedMediaWindow((playlist.startTimeUs + first.relativeStartTimeUs)/1000,
                (playlist.startTimeUs + end.relativeStartTimeUs + end.durationUs)/1000)
        }

        // Only trust the manifest currently owned by this programme player.
        // A multivariant master or a different representation cannot stand in
        // for the selected video track. Return null to consult the origin.
        fun playing(manifest: Any?, formatId: String?, height: Int, nowMs: Long): PublishedMediaWindow? {
            if (height <= 0) return null
            if (manifest is androidx.media3.exoplayer.hls.HlsManifest)
                return hls(manifest.mediaPlaylist)
            if (manifest !is androidx.media3.exoplayer.dash.manifest.DashManifest ||
                !manifest.dynamic || manifest.periodCount != 1 || formatId.isNullOrEmpty()) return null
            val match = manifest.getPeriod(0).adaptationSets.asSequence()
                .flatMap { it.representations.asSequence() }
                .singleOrNull { it.format.id == formatId && it.format.height == height } ?: return null
            return dash(manifest,0,match.index ?: return null,nowMs)
        }

        fun dash(manifest: androidx.media3.exoplayer.dash.manifest.DashManifest,
                 periodIndex: Int, index: androidx.media3.exoplayer.dash.DashSegmentIndex,
                 nowMs: Long): PublishedMediaWindow? {
            if (!manifest.dynamic || manifest.availabilityStartTimeMs <= 0) return null
            val duration = manifest.getPeriodDurationUs(periodIndex)
            val origin = manifest.availabilityStartTimeMs + manifest.getPeriod(periodIndex).startMs
            val first = index.getFirstAvailableSegmentNum(duration,nowMs*1000)
            val count = index.getAvailableSegmentCount(duration,nowMs*1000)
            if (count <= 0) return null
            val last = Math.addExact(first,count-1)
            // Low-latency manifests may advertise an incomplete tail segment.
            for (i in last downTo maxOf(first,last-2)) {
                val length = index.getDurationUs(i,duration)
                if (length <= 0) return null
                val end = origin + (index.getTimeUs(i)+length)/1000
                if (end <= nowMs) return PublishedMediaWindow(origin+index.getTimeUs(first)/1000,end)
            }
            return null
        }
    }
}

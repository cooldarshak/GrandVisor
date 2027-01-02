package app.grandvisor

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList

/** How big a feed is shown (px), read on the player's thread. */
class TileFit {
    data class Snapshot(val width: Int = Int.MAX_VALUE, val height: Int = Int.MAX_VALUE,
                        val share: Float = 1f, val qualityHeight: Int = 0, val fastStart: Boolean = false)
    @Volatile private var value = Snapshot()
    fun snapshot(): Snapshot = value
    @Synchronized fun setSize(width: Int, height: Int) {
        if (value.width != width || value.height != height) value = value.copy(width = width, height = height)
    }
    var share: Float
        get() = value.share
        @Synchronized set(share) { if (value.share != share) value = value.copy(share = share) }
    var qualityHeight: Int
        get() = value.qualityHeight
        @Synchronized set(height) { if (value.qualityHeight != height) value = value.copy(qualityHeight = height) }
    var fastStart: Boolean
        get() = value.fastStart
        @Synchronized set(start) { if (value.fastStart != start) value = value.copy(fastStart = start) }
}

/**
 * Each feed's part of the connection: by the area it shows, since that's what its rendition
 * follows, with a floor so a small tile can still hold a watchable picture.
 */
internal fun bandwidthShares(areas: List<Float>): List<Float> {
    if (areas.isEmpty()) return emptyList()
    // Reserve a feasible floor, then distribute the remaining budget by area.
    // Double intermediates avoid Float overflow from oversized/transient layouts.
    val weights = areas.map { if (it.isFinite() && it > 0f) it.toDouble() else 0.0 }
    val total = weights.sum()
    val equal = 1.0 / weights.size
    if (total == 0.0 || equal <= MIN_BANDWIDTH_SHARE) return List(weights.size) { equal.toFloat() }
    val floor = minOf(MIN_BANDWIDTH_SHARE.toDouble(), equal)
    var remaining = 1.0
    var remainingWeight = total
    val shares = DoubleArray(weights.size)
    val pending = weights.indices.toMutableSet()
    while (pending.isNotEmpty()) {
        val belowFloor = pending.filter {
            remainingWeight <= 0.0 || remaining * weights[it] / remainingWeight < floor
        }
        if (belowFloor.isEmpty()) {
            for (index in pending) shares[index] = remaining * weights[index] / remainingWeight
            break
        }
        for (index in belowFloor) {
            shares[index] = floor
            remaining = (remaining - floor).coerceAtLeast(0.0)
            remainingWeight = (remainingWeight - weights[index]).coerceAtLeast(0.0)
            pending.remove(index)
        }
    }
    return shares.map { it.toFloat() }
}

private const val MIN_BANDWIDTH_SHARE = 0.1f

/** A manual selection must not silently select an above-cap format when
 * no source rendition below its ceiling exists. */
internal fun matchesManualQuality(requestedHeight: Int, offeredHeight: Int?,
                                  candidateHeight: Int): Boolean =
    requestedHeight <= 0 || (offeredHeight != null && offeredHeight == candidateHeight)


/** Highest rendition height available without exceeding the user's manual quality choice. */
internal fun highestAvailableVideoHeightAtOrBelow(
    renditions: List<Pair<Int, Int>>,
    maxHeight: Int,
): Int? = highestEligibleVideoHeight(renditions, maxHeight) { false }

/** Exclusion indexes are in AdaptiveTrackSelection order, not manifest order.
 * Media3 owns the retry clock. Once a temporary exclusion expires, the next
 * normal selection can promote the same player without reloading the source. */
internal inline fun highestEligibleVideoHeight(
    renditions: List<Pair<Int, Int>>,
    maxHeight: Int,
    excluded: (Int) -> Boolean,
): Int? {
    var best = 0
    for (index in renditions.indices) {
        val height = renditions[index].second
        if (height > best && height <= maxHeight && !excluded(index)) best = height
    }
    return best.takeIf { it > 0 }
}

/**
 * The most pixels a tile of this size needs: the smallest rendition that fills it, or the largest
 * there is if none does.
 */
internal fun pixelCeiling(renditions: List<Pair<Int, Int>>, width: Int, height: Int): Int =
    renditions.filter { it.first >= width && it.second >= height }.minOfOrNull { it.first * it.second }
        ?: renditions.maxOfOrNull { it.first * it.second }
        ?: Int.MAX_VALUE

/**
 * Picks each feed's rendition for the size of its tile. Limiting the tracks through the player's
 * settings (a viewport) throws away what's buffered whenever a tile changes size, which stalled
 * both feeds in a swap, sound included. Here every rendition stays selected and the size only
 * guides the choice, so the feed plays on and changes quality within a chunk or two.
 *
 * All the players share one bandwidth meter, which measures the whole connection. Left alone,
 * every feed would size itself as if it had that to itself, and together they'd ask for far more
 * than there is, so each sees only its share.
 */
@OptIn(UnstableApi::class)
class TileFitSelectionFactory(
    private val fit: TileFit,
    private val directReceiver: Boolean = false,
) : AdaptiveTrackSelection.Factory() {
    override fun createAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
    ): AdaptiveTrackSelection {
        // A direct receiver has no tile-size budget. Retain the stock Auto
        // and non-video algorithms, including audio selection and buffering.
        if (directReceiver && (group.type != androidx.media3.common.C.TRACK_TYPE_VIDEO || fit.qualityHeight == 0))
            return super.createAdaptiveTrackSelection(group, tracks, type, bandwidthMeter, adaptationCheckpoints)
        return object : AdaptiveTrackSelection(
            group, tracks, type,
            object : BandwidthMeter by bandwidthMeter {
                override fun getBitrateEstimate() = (bandwidthMeter.bitrateEstimate * fit.share).toLong()
                override fun getTimeToFirstByteEstimateUs() = bandwidthMeter.timeToFirstByteEstimateUs
            },
            QUALITY_UP_AFTER_MS,
            // A shrunken tile steps down however much is buffered.
            Long.MAX_VALUE / 1_000,
            KEEP_BEFORE_UPGRADE_MS,
            // A grown tile replaces what's buffered past that, at any size.
            Int.MAX_VALUE, Int.MAX_VALUE,
            DEFAULT_BANDWIDTH_FRACTION,
            DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
            adaptationCheckpoints,
            Clock.DEFAULT,
        ) {
            private val availableRenditions = (0 until length()).map {
                getFormat(it).let { candidate -> candidate.width to candidate.height }
            }

            override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean {
                val current = fit.snapshot()
                val forcedHeight = current.qualityHeight.takeIf { it > 0 }?.let { ceiling ->
                    if (format.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_H265) {
                        val now = Clock.DEFAULT.elapsedRealtime()
                        highestEligibleVideoHeight(availableRenditions, ceiling) { isTrackExcluded(it, now) }
                    } else highestAvailableVideoHeightAtOrBelow(availableRenditions, ceiling)
                }
                val fits = if (current.qualityHeight > 0) {
                    // Fix the exact offered rung, or fail closed if no valid rung
                    // exists beneath the user's cap. Do not use an Auto fallback.
                    format.height > 0 && matchesManualQuality(
                        current.qualityHeight, forcedHeight, format.height)
                } else {
                    val ceiling = pixelCeiling(availableRenditions, current.width, current.height)
                    val fastStartCeiling = if (current.fastStart) availableRenditions
                        .filter { (width, height) -> width > 0 && height in 1..540 }
                        .maxOfOrNull { (width, height) -> width * height } else null
                    format.width <= 0 || format.height <= 0 ||
                        format.width * format.height <= minOf(ceiling, fastStartCeiling ?: ceiling)
                }
                return fits && (current.qualityHeight > 0 ||
                    super.canSelectFormat(format, trackBitrate, effectiveBitrate))
            }
        }
    }

    private companion object {
        const val QUALITY_UP_AFTER_MS = 3_000L
        const val KEEP_BEFORE_UPGRADE_MS = 4_000L
    }
}

/** A repeated explicit request can coexist with an unchanged Auto programme.
 * A new policy, an unknown source, or an explicit downgrade must still install. A healthy owner may also
 * refuse a retry that trades away another lane to satisfy the fallback. */
internal fun sameExplicitFallback(labels:List<String>,choices:List<VideoQuality>,
    installed:Map<String,Pair<Int,Int>>, proposed:Map<String,Pair<Int,Int>>,
    installedQualities:List<VideoQuality>? = null, preserveOtherLanes:Boolean = false):Boolean {
    if (labels.isEmpty() || choices.size != labels.size || labels.toSet().size != labels.size ||
        installed.size != labels.size || proposed.size != labels.size) return false
    val identical = proposed == installed
    if (!identical && (!preserveOtherLanes || installedQualities == null)) return false
    var losesLane = false
    if (installedQualities != null && installedQualities != choices) return false
    var below = false
    for ((i,label) in labels.withIndex()) {
        val (width,height) = installed[label] ?: return false
        val cap = choices[i]
        val (nextWidth,nextHeight) = proposed[label] ?: return false
        if (width <= 0 || height <= 0 || nextWidth <= 0 || nextHeight <= 0) return false
        if (nextWidth < width || nextHeight < height) losesLane = true
        if (cap == VideoQuality.AUTO) {
            if (installedQualities == null) return false
            continue
        }
        if (width > cap.maxWidth || height > cap.targetHeight) return false
        if (height < cap.targetHeight) below = true
    }
    return below && (identical || losesLane)
}


/** A newly raised explicit cap can still resolve to the installed bytes' dimensions.
 * A policy switch or lower cap must follow the normal installation path. */
internal fun unchangedExplicitUpgrade(labels: List<String>, before: List<VideoQuality>,
                                      after: List<VideoQuality>, installed: Map<String, Pair<Int, Int>>,
                                      proposed: Map<String, Pair<Int, Int>>): Boolean {
    if (before.size != labels.size || after.size != labels.size || before == after || installed != proposed) return false
    for ((index, label) in labels.withIndex()) {
        if (before[index] == after[index]) continue
        val current = installed[label]?.second ?: return false
        val cap = after[index]
        if (cap == VideoQuality.AUTO || cap.targetHeight <= current ||
            before[index] != VideoQuality.AUTO && cap.targetHeight <= before[index].targetHeight) return false
    }
    return sameExplicitFallback(labels, after, installed, proposed, after)
}

/** A quality retry cannot authorize reuse across another programme, offer or ordering.
 * The sender checks the receiver and load separately before discarding a draft. */
internal class CastQualitySnapshot(
    private val content: Long,
    private val programme: String,
    labels: List<String>,
    choices: List<VideoQuality>,
    offers: List<Any>,
    private val commentary: String? = null,
) {
    private val labels = labels.toList()
    private val choices = choices.toList()
    private val owners = offers.map { java.lang.ref.WeakReference(it) }

    private fun samePlayback(next: CastQualitySnapshot): Boolean =
        labels.isNotEmpty() && labels.size == labels.distinct().size &&
            choices.size == labels.size && next.choices.size == labels.size &&
            content == next.content && commentary == next.commentary && programme == next.programme && programme in labels &&
            labels == next.labels && owners.size == labels.size && next.owners.size == labels.size &&
            owners.indices.all { index ->
                val owner = owners[index].get()
                owner != null && owner === next.owners[index].get()
            }

    fun sameAuthority(next: CastQualitySnapshot): Boolean = choices == next.choices && samePlayback(next)

    /** A relay replacement can prioritize new inputs only while the
     * installed programme and every retained offer still have the same owner. */
    fun addedArchiveLabels(next: CastQualitySnapshot, installed: List<String>): Set<String> {
        if (labels != installed || labels.size != labels.distinct().size ||
            next.labels.size != next.labels.distinct().size || programme !in labels ||
            programme !in next.labels || content != next.content || programme != next.programme ||
            commentary != next.commentary || owners.size != labels.size || next.owners.size != next.labels.size)
            return emptySet()
        for ((index, label) in labels.withIndex()) {
            val nextIndex = next.labels.indexOf(label)
            if (nextIndex < 0) continue
            val owner = owners[index].get()
            if (owner == null || owner !== next.owners[nextIndex].get()) return emptySet()
        }
        return next.labels.filterTo(linkedSetOf()) { it !in labels }
    }

    /** An explicit onboard quality request can keep this load only when
     * its verified picture already fits the new quality cap. */
    fun changedChoices(next: CastQualitySnapshot, sizes: Map<String,Pair<Int,Int>>): Set<String>? {
        if (!samePlayback(next)) return null
        val changed = linkedSetOf<String>()
        for (index in labels.indices) {
            if (choices[index] == next.choices[index]) continue
            val label = labels[index]
            val height = sizes[label]?.second?.takeIf { it > 0 } ?: return null
            val cap = next.choices[index].targetHeight
            if (label == programme || cap > 0 && height > cap) return null
            changed.add(label)
        }
        return changed
    }

    fun retainInstalled(next: CastQualitySnapshot, current: Map<String,Pair<Int,Int>>,
                  candidate: Map<String,Pair<Int,Int>>): Boolean =
        samePlayback(next) && (sameExplicitFallback(labels,next.choices,current,candidate,choices, preserveOtherLanes = true) ||
            unchangedExplicitUpgrade(labels, choices, next.choices, current, candidate))
}

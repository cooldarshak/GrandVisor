package app.grandvisor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import app.grandvisor.tiled.AvcCpuCounters
import app.grandvisor.tiled.AvcHlsSegments
import app.grandvisor.tiled.F1HlsFeedCapture

/** Serialize an edit's arrival on Main with the media worker's IDR claim. */
internal class AvcExpansionFence {
    @Volatile var accepted = false
        private set
    private var discarded = false

    @Synchronized fun discardUnclaimed(): Boolean {
        if (accepted) return false
        discarded = true
        return true
    }

    @Synchronized fun claim(current: () -> Boolean, apply: () -> Unit): Boolean {
        if (discarded || accepted || !current()) return false
        apply()
        accepted = true
        return true
    }
}

/** Main-looper ownership. A new attempt cannot claim a retiring decoder.
 * Count only the active playback engines. Parked Media3 objects still exist. */
internal class AvcHandoffEvidence {
    enum class Phase { PREPARING, OVERLAP, HANDOFF, SINGLE_ACTIVE, RETIRING }
    private var token: Any? = null
    private var submitted by mutableStateOf<Map<String, Pair<Int,Int>>>(emptyMap())
    var phase by mutableStateOf<Phase?>(null)
        private set

    data class Presentation(val scene: app.grandvisor.scene.VideoScene, val labels: List<String>)
    var presentation by mutableStateOf<Presentation?>(null)
        private set

    fun presented(owner: Any, scene: app.grandvisor.scene.VideoScene, labels: List<String>) {
        if (owner === token && (phase == Phase.HANDOFF || phase == Phase.SINGLE_ACTIVE) &&
            scene.sources == labels.size) presentation = Presentation(scene, labels)
    }

    private var offered by mutableStateOf<Map<String, List<Pair<Int,Int>>>>(emptyMap())
    private var admitted by mutableStateOf<Map<String, Int>>(emptyMap())

    fun offers(owner: Any, labels: List<String>, sizes: List<List<Pair<Int,Int>>>, heightLimits: List<Int>) {
        if (owner === token && phase == Phase.OVERLAP && labels.size == sizes.size && sizes.size == heightLimits.size) {
            offered = labels.zip(sizes).toMap()
            admitted = labels.zip(heightLimits).toMap()
        }
    }

    fun available(label: String) = offered[label]
    fun admittedHeight(label: String): Int? = admitted[label].takeIf { phase == Phase.SINGLE_ACTIVE }
    fun supportsQualityOverlap() = phase == Phase.SINGLE_ACTIVE && replacementReserved

    fun rendition(label: String): Pair<Int,Int>? =
        if (phase == Phase.HANDOFF || phase == Phase.SINGLE_ACTIVE) submitted[label] else null

    fun swapped(owner: Any, labels: List<String>, sizes: List<Pair<Int,Int>>) {
        if (token !== owner || phase == Phase.RETIRING || phase == Phase.PREPARING) return
        if (labels.size != sizes.size || labels.distinct().size != labels.size) return
        submitted = labels.zip(sizes).toMap()
    }

    private var lateRows: java.util.concurrent.atomic.AtomicLong? = null

    private var lateBase = 0L
    fun observeDrops(owner: Any, late: java.util.concurrent.atomic.AtomicLong) {
        if (owner === token && lateRows !== late) {
            lateRows = late
            // Changing the late-row counter starts a new resource window.
            // Preserve the handoff clock and live playback motion proof.
            baselineResourceWindow(late.get())
        }
    }

    private var movingBase = 0L
    private var gapsBase = 0L
    private fun baselineResourceWindow(late: Long) {
        lateBase = late
        movingBase = movingUpdates
        gapsBase = gaps
    }

    data class Window(val updates: Long, val dropped: Long, val gaps: Long, val feeds: Int)
    private var cpuCounters: AvcCpuCounters? = null

    fun bindCpuCounters(owner: Any, counters: AvcCpuCounters?) {
        if (token === owner && phase == Phase.SINGLE_ACTIVE) cpuCounters = counters
    }

    fun resourceCpuSample(): AvcCpuCounters.Snapshot? =
        cpuCounters?.takeIf { phase == Phase.SINGLE_ACTIVE }?.snapshot()

    fun resourceWindow(): Window? {
        if (phase != Phase.SINGLE_ACTIVE) return null
        val count = lateRows?.get() ?: return null
        if (lateBase < 0 || count < lateBase) {
            baselineResourceWindow(count)
            return null
        }
        val updates = movingUpdates - movingBase
        if (updates < 2) return null
        return Window(updates, count - lateBase, gaps - gapsBase, channels.size)
    }

    private var channels = emptyList<Int>()
    private var surfaceRoot: List<AvcCamera>? = null
    private var expansionCapacity = 0
    private var replacementReserved = false
    private var installed: List<AvcCamera>? = null
    private var visible = emptyList<AvcCamera>()
    private var surfaceEpoch = 0L
    private var surfaceSpeed = 0f
    private var surfaceCadenceUs = 0L
    private class PickerSource(val generation: Long, val network: DefaultNetworkEpochReducer.Snapshot,
                               val programme: HlsMediaPlaylist,
                               val fence: AvcHlsSegments.PickerFence)
    private var pickerSource: PickerSource? = null
    private var commentary: Commentary? = null
    private var programmeRemoval: List<AvcCamera>? = null

    class Commentary(private val owner: Any, private val cameras: Map<Int, FeedPlayer>, private val primary: Int,
                     val canDetach: () -> Boolean = { false }) {
        val feed: FeedPlayer get() = cameras.getValue(primary)
        private var selectedFeed: FeedPlayer = feed

        fun ownsSelection(tile: Tile) = selectedFeed === tile.feed

        fun commit(tile: Tile): Boolean {
            val camera = tile.channel.channelId ?: return false
            if (cameras[camera] !== tile.feed ||
                !feed.commitAttachedAvcCommentary(owner, camera.takeUnless { it == primary })) return false
            selectedFeed = tile.feed
            return true
        }

        fun rollback(tile: Tile): Boolean {
            val camera = tile.channel.channelId ?: return false
            return ownsSelection(tile) && cameras[camera] === tile.feed &&
                feed.rollbackAttachedAvcCommentary(owner, camera.takeUnless { it == primary })
        }

        fun canSelect(tile: Tile): Boolean {
            val camera = tile.channel.channelId ?: return false
            return cameras[camera] === tile.feed &&
                feed.canSelectAttachedAvcCommentary(owner, camera.takeUnless { it == primary })
        }

        fun select(tile: Tile): Boolean {
            val camera = tile.channel.channelId ?: return false
            return cameras[camera] === tile.feed &&
                feed.selectAttachedAvcCommentary(owner, camera.takeUnless { it == primary })
        }

        fun selected(tile: Tile): Boolean {
            val camera = tile.channel.channelId ?: return false
            return cameras[camera] === tile.feed &&
                feed.isAttachedAvcCommentarySelected(owner, camera.takeUnless { it == primary })
        }

        fun selectOriginal() = feed.selectAttachedAvcCommentary(owner, null)
    }

    fun bindCommentary(evidenceOwner: Any, programmeLease: Any, cameras: List<AvcCamera>,
                       canDetach: () -> Boolean = { false }) {
        if (token === evidenceOwner && phase == Phase.SINGLE_ACTIVE && commentary == null &&
            cameras.isNotEmpty() && cameras == visible && cameras.first().feed === surfaceRoot?.firstOrNull()?.feed)
            commentary = Commentary(programmeLease, cameras.associate { it.channel to it.feed },
                cameras.first().channel, canDetach)
    }

    fun commentary(epoch: Long, speed: Float): Commentary? = commentary?.takeIf {
        retainedProgramme(it.feed, epoch, speed) && it.feed.hasAttachedAvcCommentary
    }

    /** Keep the original player as the audio clock only when a surviving
     * camera's exact commentary track is already selected on that player. */
    fun armProgrammeRemoval(attachment: Commentary, next: List<AvcCamera>, epoch: Long, speed: Float): Boolean {
        if (commentary(epoch, speed) !== attachment || programmeRemoval != null ||
            visible.firstOrNull()?.feed !== attachment.feed || next.isEmpty() || next.size >= visible.size ||
            next.any { it.feed === attachment.feed } || visible.filter { it in next } != next ||
            !selectedSurvivor(attachment, next)) return false
        programmeRemoval = next.toList()
        return true
    }

    private fun selectedSurvivor(attachment: Commentary, next: List<AvcCamera>): Boolean {
        if (!attachment.canDetach() ||
            next.any { it.tile.feed !== it.feed || it.tile.channel.channelId != it.channel }) return false
        val selected = next.singleOrNull { attachment.ownsSelection(it.tile) } ?: return false
        return attachment.selected(selected.tile)
    }

    fun isProgrammeRemovalArmed(next: List<AvcCamera>, epoch: Long, speed: Float): Boolean =
        programmeRemoval == next && commentary(epoch, speed)?.let { selectedSurvivor(it, next) } == true

    fun keepsDetachedSelection(next: List<AvcCamera>, epoch: Long, speed: Float): Boolean {
        val owner = commentary(epoch, speed) ?: return false
        return isProgrammeRemovalArmed(next, epoch, speed) ||
            (visible == next && next.none { it.feed === owner.feed })
    }

    fun cancelProgrammeRemoval(attachment: Commentary) {
        if (commentary === attachment) programmeRemoval = null
    }

    fun bind(owner: Any, cameras: List<AvcCamera>, epoch: Long, speed: Float, cadenceUs: Long,
             capacity: Int = cameras.size, canReplace: Boolean = false) {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE || surfaceRoot != null || cameras.isEmpty()) return
        surfaceRoot = cameras
        expansionCapacity = capacity
        replacementReserved = canReplace
        installed = cameras
        visible = cameras
        surfaceEpoch = epoch
        surfaceSpeed = speed
        surfaceCadenceUs = cadenceUs
    }

    fun verifiedCadenceUs(epoch: Long, speed: Float): Long =
        if (phase == Phase.SINGLE_ACTIVE && epoch == surfaceEpoch && speed == surfaceSpeed) surfaceCadenceUs else 0L

    fun bindPickerFence(owner: Any, generation: Long, network: DefaultNetworkEpochReducer.Snapshot,
                        programme: HlsMediaPlaylist, fence: AvcHlsSegments.PickerFence) {
        if (token === owner && phase == Phase.SINGLE_ACTIVE && generation > 0 && network.known)
            pickerSource = PickerSource(generation, network, programme, fence)
    }

    fun pickerWindow(epoch: Long, speed: Float, generation: Long?, positionMs: Long, handlerNs: Long,
                     network: DefaultNetworkEpochReducer.Snapshot):
        Pair<HlsMediaPlaylist, F1HlsFeedCapture.PickerMediaWindow>? {
        val source = pickerSource ?: return null
        if (generation != source.generation || network != source.network ||
            verifiedCadenceUs(epoch, speed) <= 0L) return null
        val unread = source.fence.snapshot() ?: return null
        if (unread.publishedNs > handlerNs || unread.cameras.size != visible.size ||
            unread.cameras.indices.any { unread.cameras[it] != visible[it].channel }) return null
        if (unread.startUs < 0 || unread.durationUs <= 0 ||
            unread.programmeStartUs - source.programme.startTimeUs != unread.startUs) return null
        val startMs = unread.startUs / 1_000L + if (unread.startUs % 1_000L == 0L) 0L else 1L
        if (startMs <= positionMs || source.fence.snapshot() !== unread) return null
        return source.programme to F1HlsFeedCapture.PickerMediaWindow(startMs, unread.programmeStartUs, unread.durationUs)
    }

    fun fetchedPickerParent(epoch: Long, speed: Float, generation: Long?, positionMs: Long,
                            handlerNs: Long, network: DefaultNetworkEpochReducer.Snapshot): AvcHlsSegments.Fetched? {
        val source = pickerSource ?: return null
        if (generation != source.generation || network != source.network || !network.known || positionMs < 0L ||
            verifiedCadenceUs(epoch, speed) <= 0L) return null
        val fetched = source.fence.fetched(network, handlerNs) ?: return null
        return fetched.takeIf {
            it.programmeStartUs - source.programme.startTimeUs == it.startUs &&
                it.startUs / 1_000L > positionMs && it.cameras == visible.map { camera -> camera.channel } &&
                source.fence.fetched(network, handlerNs) === it
        }
    }

    fun canChangeAtBoundary(next: List<AvcCamera>, epoch: Long, speed: Float): Boolean {
        if (phase != Phase.SINGLE_ACTIVE || epoch != surfaceEpoch || speed != surfaceSpeed ||
            programmeRemoval != null || visible.firstOrNull()?.feed !== surfaceRoot?.firstOrNull()?.feed ||
            visible.size < 2 || next.size !in 2..expansionCapacity || next.first() != visible.first() ||
            next.map { it.channel }.distinct().size != next.size) return false
        val current = visible.associateBy { it.channel }
        // A new owner of the same channel must independently prove continuity.
        if (next.any { camera -> current[camera.channel]?.let { it != camera } == true }) return false
        if (next.none { it.channel !in current }) return false
        return replacementReserved || (next.size > visible.size && next.take(visible.size) == visible)
    }

    fun whilePreparingLayout(next: List<AvcCamera>, epoch: Long, speed: Float): List<AvcCamera>? =
        visible.takeIf { canChangeAtBoundary(next, epoch, speed) || isProgrammeRemovalArmed(next, epoch, speed) }

    fun changeAtBoundary(owner: Any, next: List<AvcCamera>, sizes: Map<String, List<Pair<Int,Int>>>): Boolean {
        if (owner !== token || !canChangeAtBoundary(next, surfaceEpoch, surfaceSpeed)) return false
        installed = next
        visible = next
        offered = (offered + sizes).filterKeys { label ->
            next.any { it.feed.sourceStream.profileLabel == label }
        }
        admitted = (admitted + sizes.mapValues { (_, values) -> values.maxOf { it.second } }).filterKeys { it in offered }
        revealDeadline = 0L
        canReveal = { false }
        projected = false
        resetMotion(next.map { it.channel }, System.nanoTime())
        return true
    }

    private var revealDeadline = 0L
    private var canReveal: () -> Boolean = { false }
    private var projected = false

    fun retainedProgramme(feed: FeedPlayer, epoch: Long, speed: Float): Boolean =
        phase == Phase.SINGLE_ACTIVE && epoch == surfaceEpoch && speed == surfaceSpeed &&
            surfaceRoot?.firstOrNull()?.feed === feed

    fun installedLabels(): List<String>? {
        if (phase != Phase.SINGLE_ACTIVE) return null
        val sources = if (revealDeadline > android.os.SystemClock.elapsedRealtime() && canReveal())
            installed ?: return null else visible
        return sources.map { it.feed.sourceStream.profileLabel }
    }

    // Only a complete hide followed by an exact restore can reclaim the
    // original sequence. A partial shrink may have already retired lanes.
    fun retainedSurface(next: List<AvcCamera>, epoch: Long, speed: Float): List<AvcCamera>? {
        val prior = installed ?: return null
        val root = surfaceRoot ?: return null
        if (phase != Phase.SINGLE_ACTIVE || surfaceEpoch != epoch || speed != surfaceSpeed || next.isEmpty()) return null
        if (next == visible) return root
        if (programmeRemoval != null) return if (isProgrammeRemovalArmed(next, epoch, speed)) root else null
        if (visible.first().feed !== root.first().feed || next.first() != visible.first()) return null
        if (visible.filter { it in next } == next || canChangeAtBoundary(next, epoch, speed)) return root
        if (visible.size != 1 || revealDeadline <= android.os.SystemClock.elapsedRealtime() ||
            !canReveal() || next.size != prior.size || next.indices.any { i ->
                next[i].channel != prior[i].channel || next[i].feed.sourceStream != prior[i].feed.sourceStream ||
                    (i > 0 && !next[i].feed.canTransferDirectAvc)
            }) return null
        return root
    }

    fun project(owner: Any, next: List<AvcCamera>, graceMs: Long,
                canRetain: () -> Boolean, claimRestored: () -> Boolean = { true },
                authorized: () -> Boolean): Boolean {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE || next == visible ||
            visible.firstOrNull()?.feed !== surfaceRoot?.firstOrNull()?.feed ||
            canChangeAtBoundary(next, surfaceEpoch, surfaceSpeed) ||
            retainedSurface(next, surfaceEpoch, surfaceSpeed) == null) return false
        if (programmeRemoval != null &&
            (!authorized() || !isProgrammeRemovalArmed(next, surfaceEpoch, surfaceSpeed))) return false
        val restoring = next.size > visible.size
        if (restoring && !claimRestored()) return false
        if (programmeRemoval != null || restoring) {
            programmeRemoval = null
            installed = next
        }
        revealDeadline = if (next.size == 1 && visible == installed && graceMs > 0)
            android.os.SystemClock.elapsedRealtime() + graceMs else 0L
        canReveal = { canRetain() && authorized() }
        visible = next
        projected = true
        resetMotion(next.map { it.channel }, System.nanoTime())
        return true
    }

    private var startedNs = 0L
    private var lastTextureNs = -1L
    private var lastMediaUs = -1L
    private var firstMotionNs = 0L
    private var movingUpdates = 0L
    private var gaps = 0L
    private var lastMotionNs = 0L
    private var ownerTextureNs = -1L
    private var ownerMediaUs = -1L
    private var timestampObservations = 0L
    private var textureRegressions = 0L
    private var mediaRegressions = 0L

    // Count distinct TextureView updates and advancing submitted rows together.
    // This proves a moving consumer, never physical panel scan-out.
    fun updated(owner: Any, textureNs: Long, mediaUs: Long, nowNs: Long, cadenceUs: Long) {
        if (token !== owner || phase != Phase.SINGLE_ACTIVE || textureNs <= 0 || mediaUs < 0 ||
            cadenceUs <= 0 || nowNs <= lastMotionNs || nowNs < startedNs) return
        if (textureNs < ownerTextureNs) textureRegressions++
        if (mediaUs < ownerMediaUs) mediaRegressions++
        timestampObservations++
        ownerTextureNs = textureNs
        ownerMediaUs = mediaUs
        if (textureNs <= lastTextureNs || mediaUs <= lastMediaUs) return
        if (lastMediaUs >= 0 && mediaUs - lastMediaUs > 2 * cadenceUs) gaps++
        if (movingUpdates == 0L) firstMotionNs = nowNs
        movingUpdates++
        lastTextureNs = textureNs
        lastMediaUs = mediaUs
        lastMotionNs = nowNs
    }

    fun moving(ids: List<Int>, afterNs: Long, nowNs: Long): Boolean =
        phase == Phase.SINGLE_ACTIVE && (ids.size >= 2 || ids.size == 1 && projected) && channels == ids &&
            startedNs >= afterNs && movingUpdates >= 2 && nowNs - lastMotionNs in 0..250_000_000L

    fun recordMotion(trace: SelectionPresentationTrace, generation: Long, labels: Set<String>, proof: AvcSwapPair.PairProof): Boolean {
        if (phase == Phase.SINGLE_ACTIVE && movingUpdates >= 2 && startedNs >= trace.startNs &&
            lastMotionNs >= proof.confirmedNs && lastMediaUs >= proof.confirmedUs)
            trace.avcMotion(labels, generation, proof, lastMotionNs, projected)
        return trace.observedMovement()
    }

    fun motionReport() = "updates=$movingUpdates gaps=$gaps firstUpdateNs=$firstMotionNs lastUpdateNs=$lastMotionNs " +
        "timestampObservations=$timestampObservations textureRegressions=$textureRegressions submittedRegressions=$mediaRegressions"

    fun begin(owner: Any, ids: List<Int> = emptyList(), nowNs: Long = System.nanoTime()): Boolean {
        if (token != null) return false
        token = owner
        ownerTextureNs = -1
        ownerMediaUs = -1
        timestampObservations = 0
        textureRegressions = 0
        mediaRegressions = 0
        resetMotion(ids, nowNs)
        phase = Phase.PREPARING
        return true
    }

    private fun resetMotion(ids: List<Int>, nowNs: Long) {
        channels = ids.toList()
        startedNs = nowNs
        lastTextureNs = -1L
        lastMediaUs = -1L
        firstMotionNs = 0L
        lastMotionNs = 0L
        movingUpdates = 0L
        gaps = 0L
        baselineResourceWindow(lateRows?.get() ?: 0L)
    }

    fun move(owner: Any, next: Phase): Boolean {
        if (token !== owner) return false
        val valid = when (phase) {
            Phase.PREPARING -> next == Phase.OVERLAP
            Phase.OVERLAP -> next == Phase.HANDOFF
            Phase.HANDOFF -> next == Phase.SINGLE_ACTIVE
            else -> false
        }
        if (!valid && next != Phase.RETIRING) return false
        phase = next
        return true
    }

    fun finish(owner: Any) {
        if (token === owner) {
            lateRows = null
            installed = null
            surfaceRoot = null
            surfaceCadenceUs = 0L
            pickerSource = null
            cpuCounters = null
            expansionCapacity = 0
            replacementReserved = false
            projected = false
            revealDeadline = 0L
            canReveal = { false }
            visible = emptyList()
            commentary = null
            programmeRemoval = null
            presentation = null
            offered = emptyMap()
            admitted = emptyMap()
            submitted = emptyMap()
            token = null
            phase = null
        }
    }
}

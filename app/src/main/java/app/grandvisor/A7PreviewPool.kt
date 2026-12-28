package app.grandvisor

import app.grandvisor.tiled.F1DashFeedCapture
import app.grandvisor.tiled.F1HlsFeedCapture
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import app.grandvisor.tiled.HevcArchiveVodSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A hint only. A candidate must still pass the full mixed atlas, decoder
 * capacity, generation, cut, track and presentation checks in the player. */
internal object A7PreviewPool {
    const val MAX = 4
    const val MAX_LEAD_MS = 5_000L
    // Finite replays can identify upcoming demands earlier. This is a
    // preparation window only. The timing clock still owns all decisions.
    const val REPLAY_LOOKAHEAD_MS = 10_000L

    fun lookaheadMs(live: Boolean, reserve: Long, measuredReadMs: Long): Long {
        if (live) return PickerWarmSelectionPolicy.PICKER_BUDGET_MS
        val base = horizonMs(measuredReadMs)
        return if (reserve >= 2 * PickerPredecode.MIN_BUFFER_MS)
            minOf(REPLAY_LOOKAHEAD_MS, base + maxOf(2_000L, measuredReadMs.coerceAtMost(MAX_LEAD_MS)))
        else base
    }

    fun <T> replaceable(kept: List<T>, demand: List<T>): T? {
        val priority = demand.distinct().take(kept.size)
        if (priority.all(kept::contains)) return null
        return kept.lastOrNull { it !in priority }
    }
    const val PHONE_POOL_HOLD_MS = 18_000L
    const val TV_POOL_HOLD_MS = 9_000L

    fun supportedCapacity(slots: Int, television: Boolean, constrained: Boolean, spareCells: Int): Int =
        if (!television) slots else if (constrained || spareCells < 1) 0 else minOf(slots, 1)

    fun <T> rankedChannels(available: List<T>, drivers: List<String>, favourites: Set<String>,
                           cursor: Int, driverOf: (T) -> String?): List<T> {
        if (available.isEmpty()) return emptyList()
        val priority = drivers.distinct().withIndex().associate { it.value to it.index }
        val start = cursor.mod(available.size)
        val rotated = available.drop(start) + available.take(start)
        val favourite = rotated.firstOrNull { driverOf(it) in favourites && driverOf(it) !in priority }
        return rotated.sortedBy { channel ->
            val driver = driverOf(channel)
            priority[driver] ?: if (channel == favourite) priority.size else priority.size + 1
        }
    }

    fun slots(room: Int, visible: Int, reserveMs: Long, stable: Boolean, pressure: Boolean): Int {
        if (!stable || pressure || visible < 1 || reserveMs < PickerPredecode.MIN_BUFFER_MS) return 0
        val limit = if (reserveMs >= 2 * PickerPredecode.MIN_BUFFER_MS) MAX else 2
        return minOf(limit, room, app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.MAX_CLEAR_FEEDS-visible)
            .coerceAtLeast(0)
    }

    // Read the current, independently indexed parent if only the incoming
    // camera is missing. A historical network estimate is a fallback and
    // cannot authorize a cut. The renderer and loader recheck both clocks.
    fun preferIndexedParent(waitMs: Long, reserveMs: Long, speed: Float, resident: Boolean,
                            queued: Boolean = false, recentReadMs: Long = 0L, programmeReads: Int = 0): Boolean {
        val runway = waitMs - app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS
        return reserveMs >= PickerPredecode.MIN_BUFFER_MS && speed == 1f && runway > 0L &&
            (resident || queued && programmeReads == 0 && recentReadMs in 1L..runway)
    }

    fun horizonMs(recentReadMs: Long): Long =
        (PickerWarmSelectionPolicy.PICKER_BUDGET_MS + recentReadMs.coerceIn(500L, MAX_LEAD_MS / 2) +
            app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS).coerceAtMost(MAX_LEAD_MS)

    fun <T> covers(pool: List<T>, selected: List<T>): Boolean =
        selected.isNotEmpty() && selected.distinct().size == selected.size && pool.containsAll(selected)

    fun <T> overlaps(pool: List<T>, selected: List<T>): Boolean =
        selected.distinct().size == selected.size && selected.any { it in pool }

    data class Offer(val channel: Channel, val stream: PlayInfo, val height: Int)

    suspend fun inspect(channel: Channel, stream: PlayInfo, position: Long,
                        cache: FiniteArchiveMetadataReuse.Scope, factory: MediaOriginRecovery.Factory,
                        archive: HevcArchiveVodSession, codec: String, ceiling: Int, exactHeight: Int? = null,
                        retainedLabels: Set<String>? = null, gridTrial: Boolean = false, onResult: (String) -> Unit = {},
                        valid: () -> Boolean): Offer? = withContext(Dispatchers.IO) {
        val url=stream.authorizedHlsCandidateUrl ?: stream.url
        for (height in exactHeight?.let { listOf(it) } ?: listOf(270,360,540)) {
            if (!valid() || height > ceiling) break
            val (scope,receipt)=cache.withWarmReceipt()
            val capture=F1HlsFeedCapture(factory,finiteReuse=scope,speculativeMetadata=true)
            var check="NO_OFFER"
            try {
                fun current() = valid() && receipt.isCurrent()
                capture.warmMetadata(F1DashFeedCapture.Feed(stream.profileLabel,url,height,
                    stream.hlsAlternatives?.forSource(stream,url).orEmpty()),position,height,
                    inspectRendition={ report,fps ->
                        check=archive.previewPreflight(report,height,fps,codec,::current,retainedLabels,gridTrial)
                        check=="PREFLIGHT"
                    },stillCurrent=::current)
                if (check=="PREFLIGHT" && current()) return@withContext Offer(channel,stream,height)
            } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { check="UNAVAILABLE" }
            finally {
                onResult(check)
                capture.reset()
                receipt.retireReads()
                if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
                    "A7_RENDITION driver=${channel.racingNumber} height=$height result=$check")
            }
        }
        null
    }
}

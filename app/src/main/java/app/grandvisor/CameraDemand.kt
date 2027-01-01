package app.grandvisor

import app.grandvisor.tiled.F1HlsFeedCapture.PickerMediaWindow

/** One ordering for the optional camera jobs. The programme and requested
 * foreground edits never acquire a permit here. Callers retain offer checks. */
internal object CameraDemand {
    fun ownsWindow(origin:Any?, current:Any?, applied:Any?):Boolean =
        origin===current || (origin!=null && current==null && applied===origin)

    // Rolling HLS and DASH, including receiver production. Keep the
    // programme anchor and the latest addition in the first batch.
    fun rollingPriority(count:Int):Set<Int> =
        if (count>4) setOf(0,count-1) else emptySet()

    // Prefer both incoming sides of the event in the first four lanes.
    // The stable programme slot stays first, even on a two-worker device.
    fun rollingBatch(count:Int):Set<Int> {
        val mask=CameraDecision.batch(count)
        if (mask!=null) return (0 until count).filterTo(linkedSetOf()) { mask and (1L shl it)!=0L }
        return if (count>4) setOf(0,count-2,count-1) else emptySet()
    }

    fun rollingEditPrerequisites(installed: List<String>, selected: List<String>, programme: String,
                                 request: CameraDecision.Request? = null): Set<Int> {
        val programmeLane = selected.indexOf(programme)
        if (programmeLane < 0 || programme !in installed) return emptySet()
        val incoming = selected.indices.filter { selected[it] !in installed }
        if (incoming.isEmpty()) return emptySet()
        if (request != null && selected.size in 2..8) {
            val mask = incoming.fold(0L) { lanes, lane -> lanes or (1L shl lane) }
            // A plan belongs only to the same ordered selection that created the request.
            if (mask != request.requiredMask) return emptySet()
            val admitted = request.rollingReadMask(selected.size, programmeLane) ?: return emptySet()
            return selected.indices.filterTo(linkedSetOf()) { admitted and (1L shl it) != 0L }
        }
        return incoming.take(2).toSet() + programmeLane
    }

    // Foreground requests can use one slot during replenishment. Keep
    // two seconds beyond the player floor and never borrow at low memory.
    fun requestedSlots(reserve: Long, constrained: Boolean, preparing: Int): Int {
        CameraDecision.slots(reserve,constrained,preparing)?.let { return it }
        if (preparing < 0 || reserve < PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS + 2000L) return 0
        if (constrained) return deliverySlots(reserve,true,preparing)
        return when {
            reserve < 6000L -> if (preparing == 0) 1 else 0
            reserve >= 12000L -> (3-preparing).coerceIn(0,3)
            else -> deliverySlots(reserve,false,preparing)
        }
    }

    // An active programme read still permits an exact join. New network
    // work must fit a single spare lane even when several drivers arrive.
    fun foregroundLimit(limit:Int, reserve:Long, reads:Int, constrained:Boolean, thermal:Int):Int =
        CameraDecision.foregroundLimit(limit,reserve,reads,constrained,thermal) ?: when {
            reads == 0 -> limit
            reads == 1 && !constrained && thermal in 0..2 &&
                PickerWarmSelectionPolicy.directVideoAllowed(reserve,1f,reads) -> minOf(limit,1)
            else -> 0
        }

    // Diagnostic arm only. Spend slack above the programme floor on
    // concurrent transfers when the measured read can complete twice
    // before replenishment. Never expand the broker or TV worker limit.
    fun measuredSlots(reserve:Long,readMs:Long,constrained:Boolean,thermal:Int):Int {
        CameraDecision.measuredSlots(reserve,readMs,constrained,thermal)?.let { return it }
        val baseline=requestedSlots(reserve,constrained,0)
        if (baseline==0 || constrained) return baseline
        if (thermal>=3) return 1
        if (thermal<0 || readMs !in 1L..5_000L) return baseline
        val headroom=reserve-PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS-1_000L
        return when {
            headroom < readMs*2 -> 1
            reserve>=8_000L && headroom>=readMs*4 -> 3
            reserve>=6_000L && headroom>=readMs*3 -> 2
            else -> 1
        }
    }

    fun deliverySlots(reserve:Long,constrained:Boolean,preparing:Int):Int {
        if (reserve<6000 || preparing<0) return 0
        val cap=if (constrained || reserve<9000) 1 else 2
        return (cap-preparing).coerceAtLeast(0)
    }

    // All estimates use the incumbent count. A verified measured transfer
    // already covers byte delivery. Do not charge parallel lanes twice.
    fun deliveryRunway(readMs:Long, incumbents:Int):Long =
        if (readMs in 1L..5000L)
            readMs*5/4 + app.grandvisor.tiled.ArchiveCameraChange.QUEUE_LEAD_MS +
                (incumbents.coerceIn(1,10)-1)*20L else 700L

    // Fetch the parent containing the previous entry while it still has
    // runway. Near its end spend the read on the first safe continuation.
    fun deliveryParent(position:Long,current:PickerMediaWindow?,next:PickerMediaWindow?,
                       readMs:Long=0L, lanes:Int=1):PickerMediaWindow? {
        if (current==null || current.durationUs<=0 || position<current.positionMs) return next
        val remaining=current.durationUs/1000-(position-current.positionMs)
        if (remaining<=0) return next
        // Include reference reconstruction and submission margin. Stale or
        // absent observations keep the original conservative boundary.
        CameraDecision.predecessor(remaining,readMs,lanes,next!=null)?.let { return if (it) current else next }
        val runway = deliveryRunway(readMs,lanes)
        return if (remaining>=runway || next==null) current else next
    }

    // Stable ordering within equal deadlines preserves event pairing. A tap
    // or a currently active event has no future due time and goes first.
    fun <T> byDeadline(channels:List<T>,due:Map<T,Long>):List<T> =
        channels.distinct().sortedBy { due[it] ?: Long.MIN_VALUE }

    fun <T : Any> viewport(available: List<T>, installed: Set<T>, focus: T?,
                           visible: List<T>, reads: Int): List<T> {
        val eligible = available.toSet() - installed
        return (listOfNotNull(focus) + visible).distinct().filter { it in eligible }
            .take(reads.coerceAtLeast(0))
    }

    // Don't start optional competing transfers while playback is replenishing
    // or while a foreground camera already owns the preparation bandwidth.
    fun parallelLimit(reserve: Long, programme: Int, preparing: Int, tv: Boolean,
                      pressure: Boolean): Int {
        if (tv && (reserve < PickerPredecode.MIN_BUFFER_MS || preparing > 0)) return 0
        if (pressure || programme != 0 || reserve < 6_000L) return 0
        if (tv) return 1
        if (reserve < 2 * PickerPredecode.MIN_BUFFER_MS) return if (preparing == 0) 1 else 0
        return (4 - preparing.coerceIn(0,4)).coerceAtLeast(0)
    }

    /** Keep each incumbent representation on an add. The composition fitter
     * still owns the decoder envelope. Explicit quality edits use normal ABR. */
    fun incumbents(installed: Map<String, Int>, desired: Map<String, Int>,
                   overrides: Set<String>, adding: Boolean): Map<String, Int> {
        if (!adding) return emptyMap()
        return installed.filter { (label, height) ->
            height > 0 && label in desired && (label !in overrides || desired[label] == height || desired[label] == 0)
        }
    }

    /** A removal cannot make the remaining cameras more expensive.
     * Only a strict subset of this installed scene qualifies. A different
     * programme, an explicit quality edit or a new source needs a fresh fit. */
    fun retirementHeights(installed: Map<String, Int>, desired: Map<String, Int>,
                          pinned: Set<String>, programme: String?, sameOwner: Boolean): Map<String, Int> {
        if (!sameOwner || programme == null || programme !in desired ||
            desired.size < 2 || desired.size >= installed.size || !installed.keys.containsAll(desired.keys))
            return emptyMap()
        val retained = incumbents(installed, desired, pinned, true)
        if (retained.size != desired.size || retained.any { (label, height) ->
                val cap = desired.getValue(label)
                cap > 0 && height > cap
            }) return emptyMap()
        return retained
    }

    // A cold multi-camera restart may no longer have the old atlas. Keep
    // the primary and pinned sources exact. Only retry inherited onboards
    // after the full-height picture failed actual SPS/PPS admission.
    fun coldFitCandidates(desired: Map<String, Int>, cameras: Set<String>, pinned: Set<String>,
                          programme: String?, host: String): Set<String> {
        if (programme == null || programme !in desired || host !in desired ||
            desired.size !in 3..4 || desired.values.any { it != 1080 }) return emptySet()
        return desired.keys.filterTo(mutableSetOf()) {
            it in cameras && it !in pinned && it != host && it != programme
        }
    }

    // Optional cameras must never trade down a known programme rendition.
    // Leave a genuine user quality change or upgrade to the normal fitter.
    fun preservesOtherSources(before:Map<String,Pair<Int,Int>>?,after:Map<String,Pair<Int,Int>>,
                              upgraded:Set<String>):Boolean =
        before!=null && upgraded.size==1 && before.keys==after.keys && before.keys.containsAll(upgraded) &&
            before.all { (label,size) -> label in upgraded || after[label]==size }

    fun retainProgramme(height: Int, requested: Int?, automatic: Boolean, retainedAuto: Boolean,
                        qualityEdit: Boolean): Boolean =
        !qualityEdit && height > 0 && (requested == 0 && (automatic || retainedAuto) ||
            automatic && requested == height)

    fun cutReserveMs(readMs: Long, live: Boolean): Long =
        PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS + if (live) 0L else readMs.coerceIn(500L, 2_000L)

    // A warmed body and its foreground consumer must choose the same
    // representation. These three F1 rungs can use the same coded cell.
    fun smallCameraRung(height: Int?): Boolean = height == 270 || height == 360 || height == 540

    fun smallHeight(advertised: List<Int>, minimum: Int, ceiling: Int): Int? =
        advertised.filter { smallCameraRung(it) && it in minimum..ceiling }.maxOrNull()

    // The auto baseline may itself be 270p for a wide atlas. Select an
    // actual higher HEVC rung before opening a candidate. A second attempt
    // can use a smaller increase, never a change to the main rendition.
    fun recoverablePromotion(staged:Int, actual:Int?, ceiling:Int, pinned:Boolean):Boolean =
        !pinned && staged == actual && (staged == 270 || staged == 360) && staged < minOf(540,ceiling)

    fun recoverableBakedPreviews(eligible: Set<String>, actual: Map<String,Pair<Int,Int>>,
                                 directorCaps: Map<String,Int>, ceiling: (String) -> Int): Map<String,Int> =
        eligible.mapNotNull { label ->
            val height = actual[label]?.second ?: return@mapNotNull null
            val limit = minOf(ceiling(label), directorCaps[label] ?: Int.MAX_VALUE)
            if (recoverablePromotion(height, height, limit, pinned = false)) label to height else null
        }.toMap()

    // A normal add may fit below its target even without a preview request.
    // Recover only a new onboard with a measured low rendition. Retained
    // inputs, explicit choices and Director caps keep their original owners.
    fun recoverableAddition(driver: Boolean, incumbent: Boolean, pinned: Boolean,
                             requested: Int?, actual: Int?, directorTarget: Int?): Boolean {
        if (!driver || incumbent || pinned || requested == null || actual == null) return false
        val target = minOf(requested, directorTarget ?: requested, 540)
        return (actual == 270 || actual == 360) && actual < target
    }

    fun upgradeHeight(current: Int, offers: List<Pair<Int, Int>>, ceiling: Int,
                      feeds: Int, attempt: Int): Int? {
        if (current !in setOf(270,360) || feeds < 2 || attempt !in 0..1) return null
        val cap = minOf(ceiling, 540)
        val higher = offers.filter { it.first > 0 && it.second > current && it.second <= cap }
            .map { it.second }.distinct().sortedDescending()
        return higher.getOrNull(attempt)
    }

    // The capture acquires its handoff before opening the publication
    // fence. Only that same live owner permits private preparation. A
    // release or an unrelated capture must finish first.
    fun canOverlapPublication(active: Boolean, handoff: Any?, capture: Any?, release: Any?): Boolean =
        active && handoff != null && handoff === capture && release == null

    fun pendingLevel(recovered: CameraLevel, allowed: CameraLevel, reserve: Long, constrained: Boolean) =
        minOf(recovered, allowed, when {
            reserve < 6_000L -> CameraLevel.OFF
            constrained || reserve < 12_000L -> CameraLevel.METADATA
            else -> CameraLevel.COMPRESSED
        })

    fun idleHeaderFloor(constrained: Boolean) =
        if (constrained) 6_000L else 2L * PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS

    fun refundUpgrade(attempts: MutableMap<String,Int>, label: String?) {
        if (label == null) return
        val n = attempts[label] ?: return
        if (n <= 1) attempts.remove(label) else attempts[label] = n - 1
    }

    fun retryTransientUpgrade(attempts: MutableMap<String, Int>, retried: MutableSet<String>,
                              label: String, error: Exception): Boolean {
        if ((attempts[label] ?: 0) <= 0 || label in retried) return false
        val failure = app.grandvisor.tiled.CaptureFailure.from(error)
        if (!failure.retryable ||
            generateSequence(error as Throwable) { it.cause }.take(16).any {
                it is app.grandvisor.tiled.ArchiveVodMediaException && !it.retryable
            }) return false
        retried.add(label)
        refundUpgrade(attempts, label)
        return true
    }

    fun nextUpgrade(visible: Map<String,Int>, attempts: Map<String,Int>): String? =
        visible.keys.filter { (attempts[it] ?: 0) < 2 }.minByOrNull { attempts[it] ?: 0 }

    fun visiblePreviews(previous: Map<String,Int>, incoming: Set<String>, actual: Map<String,Int>,
                        pinned: Set<String>, ceiling: (String) -> Int) = actual.filter { (label, height) ->
        height > 0 && label !in pinned && height < ceiling(label) &&
            (previous[label] == height || label in incoming && height in setOf(270,360,540))
    }

    // These heights belong to a particular installed atlas. Director-owned
    // renditions are intentional, so normal preview upgrades must ignore them.
    fun directorHeights(previous: Map<String,Int>, targets: Map<String,Int>, actual: Map<String,Int>,
                        pinned: Set<String>, ceiling: (String) -> Int) = actual.filter { (label, height) ->
        height > 0 && label !in pinned && height <= ceiling(label) &&
            (targets[label]?.let { height <= it } ?: (previous[label] == height))
    }

    data class Phase(val intervalMs: Long, val delayMs: Long, val targetMs: Long)
    fun phase(cutsUs: List<Long>, positionMs: Long, bucket: Int, random: kotlin.random.Random): Phase? {
        val edges = cutsUs.map { it / 1000L }.distinct().sorted()
        val pair = edges.zipWithNext().firstOrNull { (a,b) -> b > positionMs && b-a >= 4 } ?: return null
        val span = pair.second - pair.first
        val target = phaseMs(span, bucket, random)
        val wait = (pair.first + target - positionMs).mod(span)
        return Phase(span, wait, target)
    }

    // Generate a fresh angle within an observed interval and use each
    // quarter once per cycle. Start the real timer only on dispatch.
    fun phaseMs(intervalMs: Long, bucket: Int, random: kotlin.random.Random): Long {
        require(intervalMs >= 4 && bucket in 0..3)
        return random.nextLong(intervalMs * bucket / 4, intervalMs * (bucket + 1) / 4)
    }
}

// Playback-looper bookkeeping only. The URL is compared in memory and must
// never be included in diagnostic messages or retained in persisted state.
internal data class CameraRequest(
    val content:Long, val channel:Channel, val director:Boolean, val epoch:Long,
    val display:Long, val cast:Long, val permission:Long, val network:Any, val scope:Any,
    private val locator:String, val height:Int, val parentUs:Long, val durationUs:Long,
    val draft:Boolean=false
) {
    val hasMediaParent get() = durationUs > 0L
    fun prerequisites() = if (hasMediaParent) copy(parentUs = -1L, durationUs = 0L) else this

    override fun toString()="CameraRequest(driver=${channel.racingNumber},height=$height)"
}

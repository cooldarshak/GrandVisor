package app.grandvisor

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Correlate decisions with consumption at the caller, not an unrelated JNI count. */
internal object PlanA31OwnerTrace {
    private val owners = AtomicLong()
    private val activeControls = AtomicReference<ControlCapture?>()
    private val activeOperations = AtomicReference<OperationCapture?>()
    val controlCapture get() = activeControls.get()
    val observingOperations get() = DiagnosticLogs.recording || activeOperations.get() != null

    enum class Effect {
        COMPLETED, FAILED, SKIPPED, ACTIVE, QUEUED, FULL, CLOSED, WAIT, GRANTED, DENIED,
        BODY_PROGRESS, RESPONSE_ONLY, CANCELLED,
    }

    fun beginControls(): ControlCapture? = ControlCapture().takeIf { activeControls.compareAndSet(null,it) }

    fun beginOperations(): OperationCapture? =
        OperationCapture().takeIf { activeOperations.compareAndSet(null, it) }

    /** Retain a bounded process sample during the qualification run. This
     * verifies sampled app effects, never native activity outside these hooks. */
    class OperationCapture internal constructor(private val limit: Int = 8192) {
        private data class Key(val owner: Long, val operation: String, val generation: Long, val ticket: Long)
        private class Counts {
            var records = 0
            var invoked = 0
            var accepted = 0
            var consumed = 0
            var reference = 0
        }

        private val routes = mutableMapOf<String, MutableMap<String, Counts>>()
        private val terminalSelections = mutableSetOf<Key>()
        private val reasons = mutableMapOf<String,Int>()
        private val scheduleSkips = mutableMapOf<String,Int>()
        private val consumedSelections = mutableSetOf<Key>()
        private val referenceSelections = mutableSetOf<Key>()
        private val publications = mutableSetOf<Key>()
        private val controlOutcomes = mutableSetOf<Key>()
        private val metadataLookups = mutableSetOf<Key>()
        private val avcDecisions = mutableSetOf<Key>()
        private var metadataPayloadMismatches = 0
        private data class Admission(val lane: String, val queued: Boolean, val native: Boolean, val unmatched: Boolean)
        private val archiveAdmissions = mutableMapOf<Key, Admission>()
        private var unmatchedArchiveClaims = 0
        private val nativeArchiveGrantsByRoute = mutableMapOf<String, Int>()
        private data class OriginProbe(val route: String, val native: Boolean, var ended: Boolean = false)
        private val originProbes = mutableMapOf<Key, OriginProbe>()
        private val originProbeEffects = mutableMapOf<String, Int>()
        private val nativeOriginBodyProgress = mutableMapOf<String, Int>()
        private var unmatchedOriginProbes = 0
        private val startedSelections = mutableMapOf<Key, String>()
        private val reservations = mutableMapOf<Key, String>()
        private val grants = mutableSetOf<Key>()
        private var unmatchedPermissions = 0
        private val completedSelections = mutableMapOf<String, Int>()
        private var findings = 0
        private var recorded = 0
        private var discarded = 0
        private var finished = false

        // ArchiveBufferPolicy serializes each lane's receipts under the admission lock.
        // The capture can open while a waiter is already queued. Keep that chain
        // for contradiction checks without crediting its grants or fallback work.
        private fun admission(key: Key, route: String, effect: Effect?, native: Boolean): Admission? {
            if (key.owner <= 0 || key.generation < 0 || key.ticket <= 0) return null
            val previous = archiveAdmissions[key]
            val lane = route.substringBefore('_')
            val unmatched = when (route) {
                "FOREGROUND_ENTER", "PREFETCH_ENTER" -> {
                    if (previous != null || effect != Effect.ACTIVE && effect != Effect.QUEUED &&
                        effect != Effect.FULL && effect != Effect.CLOSED) return null
                    false
                }
                "FOREGROUND_TRY_CLAIM", "PREFETCH_TRY_CLAIM" -> {
                    if (effect != Effect.ACTIVE && effect != Effect.WAIT && effect != Effect.CLOSED) return null
                    // A native queue can retire to local fallback but cannot reopen
                    // until its incumbent and all existing waiters have drained.
                    if (previous != null && (previous.lane != lane || !previous.queued || !previous.native && native))
                        return null
                    previous?.unmatched ?: true
                }
                else -> return null
            }
            return Admission(lane, effect == Effect.QUEUED || effect == Effect.WAIT, native, unmatched)
        }

        @Synchronized internal fun record(owner: Long, operation: String, generation: Long, ticket: Long,
                                          invoked: Boolean, accepted: Boolean, consumed: Boolean,
                                          reference: Boolean, route: String, reason: String, effect: Effect? = null) {
            if (finished) return
            if (recorded >= limit) {
                discarded++
                return
            }
            recorded++
            val key = Key(owner, operation, generation, ticket)
            if (operation == "selection.restore" || operation == "session.reserve" || operation == "session.claim") {
                val restore = operation == "selection.restore"
                val authority = route.substringBefore('_')
                val grant = effect == Effect.GRANTED
                val platform = authority == "PLATFORM"
                val valid = (authority == "ORDINARY" || authority == "CANDIDATE" || platform) &&
                    (if (restore) route == authority && generation == ticket
                     else route.substringAfter('_', "") in listOf("QUALITY", "COMMENTARY")) &&
                    generation >= 0 && ticket > 0 && (grant || effect == Effect.DENIED) &&
                    when (reason) {
                        "PLATFORM_ROUTE" -> platform && !invoked && reference && !accepted && !consumed
                        "NONE" -> grant && !platform && invoked && accepted && consumed && !reference
                        "STALE" -> !grant && !reference && !accepted && !consumed && (!platform || !invoked)
                        "NATIVE_REFUSED" -> !grant && !platform && invoked && !reference && !accepted && !consumed
                        else -> false
                    }
                if (!valid || grant && !grants.add(key)) {
                    findings++
                    return
                }
                if (operation == "session.reserve") {
                    if (reservations.put(key, route) != null) {
                        findings++
                        return
                    }
                } else if (grant) {
                    val prior = key.copy(operation = if (restore) "selection.begin" else "session.reserve")
                    val source = if (restore) startedSelections[prior] else reservations[prior]
                    if (source == null && !(restore && platform && prior in referenceSelections)) {
                        unmatchedPermissions++
                        return
                    }
                    val matched = if (restore)
                        platform || source == (if (authority == "ORDINARY") "ORDINARY" else "OTHER")
                    else source == route && prior in grants
                    if (!matched) {
                        findings++
                        return
                    }
                }
            }
            if (operation == "archive.admit") {
                val receipt = admission(key, route, effect, accepted)
                val allowedFallback = reason == "NATIVE_REFUSED" || reason == "NATIVE_UNAVAILABLE" ||
                    reason == "PLATFORM_ROUTE"
                if (receipt == null || accepted == reference || accepted != consumed ||
                    accepted && (!invoked || reason == "STALE") || reference && !allowedFallback) {
                    findings++
                    return
                }
                archiveAdmissions[key] = receipt
                if (receipt.unmatched) {
                    unmatchedArchiveClaims++
                    return
                }
            }
            if (operation == "origin.admit" && effect != null) {
                val terminal = effect == Effect.BODY_PROGRESS || effect == Effect.RESPONSE_ONLY ||
                    effect == Effect.FAILED || effect == Effect.CANCELLED
                val prior = originProbes[key]
                val authority = if (accepted) {
                    invoked && consumed && !reference && reason == "NONE"
                } else {
                    !consumed && reference && if (invoked) reason == "NATIVE_REFUSED"
                    else reason == "NATIVE_UNAVAILABLE" || reason == "PLATFORM_ROUTE"
                }
                val valid = generation >= 0 && ticket > 0 &&
                    (route == "PROGRAMME" || route == "PREPARATION") && if (terminal) {
                    val terminalReason = reason == "NONE" || effect == Effect.CANCELLED &&
                        (reason == "NETWORK_CHANGED" || reason == "SUPERSEDED" && route == "PREPARATION")
                    !invoked && !accepted && !consumed && !reference && terminalReason &&
                        (prior == null || prior.route == route && !prior.ended)
                } else {
                    prior == null && (effect == Effect.GRANTED || effect == Effect.QUEUED ||
                        effect == Effect.WAIT || effect == Effect.FULL) && authority
                }
                if (!valid) {
                    findings++
                    return
                }
                val effectKey = "$route/${effect.name}"
                originProbeEffects[effectKey] = (originProbeEffects[effectKey] ?: 0) + 1
                if (effect == Effect.GRANTED) {
                    originProbes[key] = OriginProbe(route, accepted)
                } else if (terminal) {
                    if (prior == null) {
                        unmatchedOriginProbes++
                        originProbes[key] = OriginProbe(route, native = false, ended = true)
                    } else {
                        prior.ended = true
                        if (prior.native && effect == Effect.BODY_PROGRESS)
                            nativeOriginBodyProgress[route] = (nativeOriginBodyProgress[route] ?: 0) + 1
                    }
                }
            }
            val conflict = when (operation) {
                "selection.publish" -> {
                    val valid = when (route) {
                        "ORDINARY", "CANDIDATE" -> invoked && (
                            accepted && consumed && !reference && reason == "NONE" ||
                            !consumed && !reference && reason == "STALE" ||
                            !accepted && !consumed && reference && reason == "NATIVE_REFUSED")
                        "PLATFORM" -> !invoked && !accepted && !consumed && reference && reason == "PLATFORM_ROUTE"
                        "SHADOW" -> invoked && !accepted && !consumed && reference && reason == "SHADOW"
                        else -> false
                    }
                    !valid || effect != null || generation < 0 || ticket <= 0 || !publications.add(key)
                }
                "selection.begin", "selection.accept", "selection.cancel" -> when {
                    consumed -> !consumedSelections.add(key) || key in referenceSelections
                    reference -> { referenceSelections.add(key); key in consumedSelections }
                    else -> false
                }
                "metadata.lookup" -> {
                    if (route == "PLAYLIST_PAYLOAD_MISMATCH" || route == "INIT_PAYLOAD_MISMATCH") metadataPayloadMismatches++
                    val valid = effect == null && (route.startsWith("PLAYLIST_") || route.startsWith("INIT_")) &&
                        when (route.substringAfter('_')) {
                            "HIT", "KNOWN_MISS", "COLD_MISS" -> invoked && accepted && consumed && !reference && reason == "NONE"
                            "REFERENCE" -> reference && !accepted && !consumed && when (reason) {
                                "SHADOW" -> true
                                "NATIVE_REFUSED" -> invoked
                                "NATIVE_UNAVAILABLE", "PLATFORM_ROUTE" -> !invoked
                                else -> false
                            }
                            else -> false // Payload mismatches fail closed and invalidate qualification.
                        }
                    !valid || ticket <= 0 || !metadataLookups.add(key)
                }
                "archive.avc.timing", "archive.avc.phase_rows", "archive.avc.stitch", "archive.avc.planes" -> {
                    val expected = when (operation) {
                        "archive.avc.timing" -> "AVC_GOP_PLAN"
                        "archive.avc.phase_rows" -> "AVC_PHASE_ROWS"
                        "archive.avc.stitch" -> "AVC_VIDEO_QUEUE"
                        else -> "AVC_I420_POOL"
                    }
                    val validIdentity = if (operation == "archive.avc.timing") generation >= 0 && ticket > 0
                        else generation > 0 && ticket >= 0
                    !validIdentity || owner <= 0 || !invoked || !accepted || !consumed || reference ||
                        route != expected || reason != "NONE" || effect != null || !avcDecisions.add(key)
                }
                "session.control" -> !controlOutcomes.add(key)
                else -> false
            }
            val terminalConflict = consumed && (operation=="selection.accept" || operation=="selection.cancel") &&
                !terminalSelections.add(key.copy(operation="selection.terminal"))
            val abandoned = operation.startsWith("selection.") && accepted && !consumed && reason!="STALE"
            if (conflict || terminalConflict || abandoned ||
                accepted && (!invoked || reference) || consumed && (!accepted || reason == "STALE")) {
                findings++
                return
            }
            if (reference || accepted && !consumed) {
                val reasonKey="$operation/$route/$reason"
                reasons[reasonKey]=(reasons[reasonKey] ?: 0)+1
            }
            if (operation == "archive.schedule" && !invoked && !reference) {
                val reasonKey = "$route/$reason"
                scheduleSkips[reasonKey] = (scheduleSkips[reasonKey] ?: 0) + 1
            }
            if (consumed) when (operation) {
                "archive.admit" -> if (effect == Effect.ACTIVE)
                    nativeArchiveGrantsByRoute[route] = (nativeArchiveGrantsByRoute[route] ?: 0) + 1
                "selection.begin" -> startedSelections[key] = route
                "selection.accept", "selection.cancel" -> {
                    val startedRoute = startedSelections.remove(key.copy(operation = "selection.begin"))
                    if (operation == "selection.accept" && startedRoute == route)
                        completedSelections[route] = (completedSelections[route] ?: 0) + 1
                }
            }
            val counts = routes.getOrPut(operation) { mutableMapOf() }.getOrPut(route) { Counts() }
            counts.records++
            if (invoked) counts.invoked++
            if (accepted) counts.accepted++
            if (consumed) counts.consumed++
            if (reference) counts.reference++
        }

        @Synchronized fun finish(): JSONObject {
            finished = true
            activeOperations.compareAndSet(this, null)
            val operations = JSONObject()
            for ((operation, byRoute) in routes) {
                val totals = JSONObject()
                for ((route, counts) in byRoute) totals.put(route, JSONObject()
                    .put("records", counts.records).put("invoked", counts.invoked)
                    .put("accepted", counts.accepted).put("consumed", counts.consumed)
                    .put("reference", counts.reference))
                operations.put(operation, totals)
            }
            return JSONObject().put("scope", "SAMPLED_CALLER_RECEIPTS")
                .put("recorded", recorded).put("discarded", discarded).put("findings", findings)
                .put("fallbackAndUnusedByRoute",JSONObject(reasons))
                .put("archiveScheduleSkipsByRoute",JSONObject(scheduleSkips))
                .put("metadataPayloadMismatches", metadataPayloadMismatches)
                .put("unfinishedNativeSelections",startedSelections.size)
                .put("completedSelectionsByRoute", JSONObject(completedSelections))
                .put("nativeArchiveGrantsByRoute", JSONObject(nativeArchiveGrantsByRoute))
                .put("originProbeEffectsByRoute", JSONObject(originProbeEffects))
                .put("nativeOriginBodyProgressByRoute", JSONObject(nativeOriginBodyProgress))
                .put("unmatchedOriginProbes", unmatchedOriginProbes)
                .put("unfinishedOriginProbes", originProbes.values.count { !it.ended })
                .put("unmatchedArchiveClaims", unmatchedArchiveClaims)
                .put("unmatchedPermissions", unmatchedPermissions)
                .put("operations", operations)
        }
    }

    /** Count terminal control receipts by route. A returned platform callback
     * does not establish frame presentation, audio output or decoder startup. */
    class ControlCapture internal constructor() {
        private class Counts {
            var completed = 0L
            var nativeCompleted = 0L
            var failed = 0L
            var skipped = 0L
        }
        private val routes = mutableMapOf<String,Counts>()
        private var finished = false

        @Synchronized internal fun record(route: String, effect: Effect, consumed: Boolean) {
            if (finished) return
            val counts = routes.getOrPut(route) { Counts() }
            when (effect) {
                Effect.COMPLETED -> {
                    counts.completed++
                    if (consumed) counts.nativeCompleted++
                }
                Effect.FAILED -> counts.failed++
                Effect.SKIPPED -> counts.skipped++
                else -> error("Expected a terminal playback control effect")
            }
        }

        @Synchronized fun finish(): JSONObject {
            finished = true
            activeControls.compareAndSet(this,null)
            val byRoute = JSONObject()
            for ((route,counts) in routes) byRoute.put(route,JSONObject()
                .put("completed",counts.completed).put("nativeCompleted",counts.nativeCompleted)
                .put("failed",counts.failed).put("skipped",counts.skipped))
            return JSONObject().put("scope","CONTROL_CALLBACKS_ONLY").put("routes",byRoute)
        }
    }

    class Owner {
        private val identity by lazy { owners.incrementAndGet() }
        private val sequence = AtomicLong()
        private var lastRenderReceiptNs: Long? = null

        /** Sample the correlated event while retaining the existing per-frame counters. */
        fun render(operation: String, generation: Long, frame: Long, route: String = "SCREEN_RENDER_SAMPLE") {
            if (!DiagnosticLogs.recording && activeOperations.get() == null) return
            val now = System.nanoTime()
            if (lastRenderReceiptNs?.let { now-it < 1_000_000_000L } == true) return
            lastRenderReceiptNs = now
            decision(operation,generation,frame,true,true,true,false,route)
        }

        // A verified platform event is neither a Rust invocation nor a
        // Kotlin reference calculation. Keep its counts separate.
        fun mediaFrame(generation: Long, renderTimeMs: Long, composed: Boolean) {
            if (generation < 0 || renderTimeMs < 0) return
            decision("platform.media",generation,renderTimeMs,false,false,false,false,
                if (composed) "MEDIA3_COMPOSED_FRAME" else "MEDIA3_DIRECT_FRAME", effect=Effect.COMPLETED)
        }

        fun metadataLookup(generation: Long, ticket: Long, kind: Int, outcome: String, invoked: Boolean,
                           accepted: Boolean, reference: Boolean, reason: String) {
            if (!DiagnosticLogs.recording && activeOperations.get() == null) return
            val route = if (kind == 1) "PLAYLIST_$outcome" else "INIT_$outcome"
            decision("metadata.lookup", generation, ticket, invoked, accepted, accepted, reference, route, reason)
        }

        fun schedule(generation:Long, group:Long, operation:Int, invoked:Boolean, accepted:Boolean, skip:String?=null) {
            decision("archive.schedule", generation, group, invoked, accepted, accepted, !accepted && skip == null,
                if (operation == 1) "WARM_LIMIT" else "MEMORY_LIMIT",
                skip ?: if (accepted) "NONE" else if (invoked) "NATIVE_REFUSED" else "PLATFORM_ROUTE")
        }

        fun decision(operation:String,generation:Long,ticket:Long,invoked:Boolean,accepted:Boolean,
                     consumed:Boolean,reference:Boolean,route:String,reason:String = "NONE", effect:Effect? = null) {
            activeOperations.get()?.record(identity, operation, generation, ticket, invoked, accepted,
                consumed, reference, route, reason, effect)
            if (!DiagnosticLogs.recording) return
            android.util.Log.i("PitwallA31Owner","A31_OWNER session=${PlanA22Launch.processSession} operation=$operation owner=$identity " +
                "generation=$generation ticket=$ticket sequence=${sequence.incrementAndGet()} " +
                "invoked=$invoked accepted=$accepted consumed=$consumed reference=$reference route=$route reason=$reason" +
                if (effect != null) " effect=$effect" else "")
        }
    }
}

package app.grandvisor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** Explicit setup only. Recovery after a seek takes multiple healthy samples.
 * A denied admission is not a finished attempt. Each worker still uses the
 * ordinary picker timeout. None of this time is moved into a timed selection. */
internal object A12Preparation {
    const val SETUP_MS = 15_000L

    suspend fun <T: Any> await(
        lanes: List<T>, valid: () -> Boolean, admitted: () -> Boolean,
        request: (T, CompletableDeferred<Boolean>) -> Boolean,
        verify: () -> Boolean,
        nowMs: () -> Long = { System.nanoTime()/1_000_000L },
        pause: (suspend () -> Unit)? = null
    ): Boolean {
        if (lanes.isEmpty() || lanes.distinct().size != lanes.size) return false
        val start = nowMs()
        val pending = mutableMapOf<T, Pair<Long, CompletableDeferred<Boolean>>>()
        val confirmed = mutableSetOf<T>()
        try {
            while (valid() && nowMs()-start in 0L until SETUP_MS) {
                for ((lane, work) in pending.toMap()) {
                    val (sent, receipt) = work
                    if (receipt.isCompleted) {
                        if (!receipt.isCancelled && receipt.await()) confirmed.add(lane)
                    } else if (nowMs()-sent >= PickerWarmSelectionPolicy.PICKER_BUDGET_MS) {
                        receipt.cancel()
                    } else continue
                    pending.remove(lane)
                }
                if (admitted()) {
                    if (confirmed.size == lanes.size) {
                        if (verify() && valid()) return true
                        // Same-parent check failed. Reacquire exact receipts for
                        // the new window, even for a lane which finished early.
                        confirmed.clear()
                    }
                    for (lane in lanes) {
                        if (lane in confirmed || lane in pending) continue
                        val receipt = CompletableDeferred<Boolean>()
                        pending[lane] = nowMs() to receipt
                        if (!request(lane, receipt)) {
                            receipt.cancel()
                            pending.remove(lane)
                        }
                    }
                    if (pending.isNotEmpty() && pending.values.all { it.second.isCompleted }) {
                        // An immediate cache hit needs no extra polling delay.
                        if (pending.values.all { !it.second.isCancelled && it.second.await() }) {
                            confirmed.addAll(pending.keys)
                            pending.clear()
                            if (confirmed.size == lanes.size && verify() && valid()) return true
                        }
                    }
                }
                // Listen only to outstanding work. A refused request or an
                // immediate failure must not produce a busy retry loop.
                if (pause != null) pause() else {
                    val waiting = pending.values.map { it.second }.filterNot { it.isCompleted }
                    val remaining = (SETUP_MS - (nowMs() - start)).coerceIn(0L, 125L)
                    if (waiting.isEmpty()) delay(remaining)
                    else withTimeoutOrNull(remaining) {
                        select<Unit> { for (receipt in waiting) receipt.onJoin { } }
                    }
                }
            }
            return false
        } finally {
            pending.values.forEach { it.second.cancel() }
        }
    }
}

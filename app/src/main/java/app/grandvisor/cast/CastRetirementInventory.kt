package app.grandvisor.cast

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Wait on executor termination outside Main. Cancelling the observer
 * interrupts its wait without interrupting media cleanup itself. */
internal suspend fun awaitRelayWorkerTermination(vararg executors: ExecutorService): Boolean =
    runInterruptible(Dispatchers.IO) {
        executors.all { it.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS) }
    }

/** Main-owned bounded inventory of asynchronously closing media owners.
 * A close request is not a release acknowledgement. */
internal class CastRetirementInventory<T:Any>(
    private val maxOwners:Int,
    private val verified:(T)->Boolean,
) {
    init { require(maxOwners > 0) }
    private val owners = mutableListOf<T>()
    fun prune() { owners.removeAll { verified(it) } }
    fun hasPending():Boolean { prune(); return owners.isNotEmpty() }
    fun track(owner:T): Boolean {
        prune()
        if (verified(owner) || owners.any { it === owner }) return false
        check(owners.size < maxOwners) { "Cast asynchronous retirement admission exhausted" }
        owners += owner
        return true
    }
    fun size():Int { prune(); return owners.size }
    fun pendingOwners(): List<T> { prune(); return owners.toList() }
}

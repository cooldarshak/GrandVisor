package app.grandvisor.cast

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
    fun track(owner:T) {
        prune()
        if (verified(owner) || owners.any { it === owner }) return
        check(owners.size < maxOwners) { "Cast asynchronous retirement admission exhausted" }
        owners += owner
    }
    fun size():Int { prune(); return owners.size }
    fun pendingOwners(): List<T> { prune(); return owners.toList() }
}

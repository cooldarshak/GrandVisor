package app.grandvisor

/** One process-wide optional HTTP admission across all media providers.
 * Mandatory playback never waits on these slots. Native additionally guards
 * its finite 12-handle table; this cap prevents optional work from consuming
 * more than ten upstream opens even across several provider/scene owners. */
internal class SpeculativeRequestSlots(private val capacity:Int=10) {
    init { require(capacity>0) }
    class Lease internal constructor()
    private val owners=mutableSetOf<Lease>()
    @Synchronized fun reserve():Lease? {
        if(owners.size>=capacity)return null
        return Lease().also{owners.add(it)}
    }
    @Synchronized fun release(lease:Lease) { check(owners.remove(lease)) }
    @Synchronized fun active():Int=owners.size
    companion object { val process=SpeculativeRequestSlots() }
}

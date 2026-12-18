package app.grandvisor

/** Bound active + constructing + retiring provider owners, including failed
 * shutdowns. Returning a lease requires confirmed retirement (or no engine
 * constructed). No queue can accumulate more tasks than admitted owners. */
internal class MediaProviderRetirementSlots(private val limit:Int=3) {
    init { require(limit>0) }
    class Lease internal constructor()
    private val owners=mutableSetOf<Lease>()
    @Synchronized fun reserve():Lease? {
        if(owners.size>=limit)return null
        return Lease().also{owners.add(it)}
    }
    @Synchronized fun retired(lease:Lease) {
        check(owners.remove(lease)){"Provider owner already retired"}
    }
    @Synchronized fun activeOwners():Int=owners.size
}

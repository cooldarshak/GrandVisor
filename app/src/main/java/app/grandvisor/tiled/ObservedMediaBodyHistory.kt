package app.grandvisor.tiled

/** Bounded diagnostic history of HTTP attempts, independent of cache eviction.
 * An empty log cannot establish that a body has never been requested. */
internal class ObservedMediaBodyHistory(private val capacity: Int = 4_096) {
    enum class Result { FIRST_OBSERVED_REQUEST, PRIOR_OBSERVED_REQUEST }
    private data class Body(val addressHash: Int, val position: Long, val length: Long)
    private val bodies = HashSet<Body>()
    private var logEpoch: Int? = null
    private var networkGeneration = -1L

    @Synchronized fun opened(epoch: Int, network: Long, addressHash: Int,
                             position: Long, length: Long): Result? {
        val current = logEpoch
        if (current != null && (epoch < current || epoch == current && network < networkGeneration)) return null
        if (epoch != current || network != networkGeneration) {
            logEpoch = epoch
            networkGeneration = network
            bodies.clear()
        }
        val body = Body(addressHash, position, length)
        return when {
            body in bodies -> Result.PRIOR_OBSERVED_REQUEST
            bodies.size == capacity -> null
            else -> {
                bodies.add(body)
                Result.FIRST_OBSERVED_REQUEST
            }
        }
    }
}

package app.grandvisor

/** A request is not a receipt. Retry only a measured shortfall, with a
 * bounded backoff per exact feed owner. Time spent waiting for motion,
 * programme reserve or the editor never consumes an attempt. */
internal class A13Promotion<T : Any> {
    private data class Attempt(val count: Int, val nextMs: Long)
    private val attempts = java.util.IdentityHashMap<T, Attempt>()

    fun pending(feed: T) = attempts.containsKey(feed)

    fun exhausted(feed: T) = (attempts[feed]?.count ?: 0) >= 3

    fun due(feed: T, now: Long): Boolean {
        val attempt = attempts[feed] ?: return true
        return attempt.count < 3 && now >= attempt.nextMs
    }

    fun requested(feed: T, now: Long) {
        val count = (attempts[feed]?.count ?: 0) + 1
        attempts[feed] = Attempt(count, now + if (count == 1) 3_000L else 9_000L)
    }

    fun forget(feed: T) { attempts.remove(feed) }
    fun retain(current: List<T>) { attempts.keys.removeAll { feed -> current.none { it === feed } } }
    fun clear() { attempts.clear() }
}

package app.grandvisor

/** Pure picker transaction plan. Preserve silent-first replacement order
 * supplied by the caller, consume every requested operation exactly once. */
internal object FeedSelectionBatch {
    data class Plan<T,C>(val replacements:List<Pair<T,C>>,val removals:List<T>,val additions:List<C>)
    fun <T,C> plan(removing:List<T>, adding:List<C>):Plan<T,C> {
        require(removing.distinct().size==removing.size && adding.distinct().size==adding.size)
        val swaps=minOf(removing.size,adding.size)
        return Plan(removing.take(swaps).zip(adding.take(swaps)),removing.drop(swaps),adding.drop(swaps))
    }
}

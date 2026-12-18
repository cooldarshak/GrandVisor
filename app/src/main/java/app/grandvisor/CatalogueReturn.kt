package app.grandvisor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal class CatalogueReturn(val run:Long, val owner:Any) {
    private val acknowledged = CompletableDeferred<Long>()
    fun acknowledge(actual:Any, resumed:Boolean, visible:Boolean, now:Long):Boolean =
        owner === actual && resumed && visible && now >= run && acknowledged.complete(now-run)
    suspend fun awaitMs():Long? = withTimeoutOrNull(1_500L) { acknowledged.await() }
    fun retire() { acknowledged.cancel() }
}

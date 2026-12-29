package app.grandvisor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

// Preserve the legacy benchmark fields without inspecting the radio or exporting
// the OS network handle. Different processes cannot prove a matching route.
private val processTag by lazy { java.util.UUID.randomUUID().toString() }
internal fun DefaultNetworkEpochReducer.Snapshot.diagnosticTag(): String? =
    if (known && handle != null) "default:$processTag:$generation" else null

/** Observe validation and changes of the default route only. */
internal data class PlanSProgressiveNetwork(val transport:String,val validated:Boolean,private val routeIdentity:Long?=null){
    fun matchesValidatedEpoch(epoch: DefaultNetworkEpochReducer.Snapshot): Boolean =
        validated && epoch.known && routeIdentity != null && routeIdentity == epoch.handle
    fun json()=JSONObject().put("transport",transport).put("validated",validated)
    fun resumeKey():String?=routeIdentity?.takeIf{validated}?.let{ handle->
        java.security.MessageDigest.getInstance("SHA-256").digest("default:$handle".toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    companion object{
        fun observe(context:Context):PlanSProgressiveNetwork=runCatching{
            val cm=context.getSystemService(ConnectivityManager::class.java)
            val network=cm?.activeNetwork
            val cap=cm?.getNetworkCapabilities(network)
                ?:return@runCatching PlanSProgressiveNetwork("UNKNOWN",false)
            val epoch = DefaultNetworkEpoch.snapshot()
            val tag = epoch.takeIf { it.handle == network?.networkHandle }?.diagnosticTag()
            PlanSProgressiveNetwork(tag ?: "UNKNOWN",cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),network?.networkHandle)
        }.getOrDefault(PlanSProgressiveNetwork("UNKNOWN",false))
    }
}

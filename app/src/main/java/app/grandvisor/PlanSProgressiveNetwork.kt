package app.grandvisor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

/** Observe the actual OS default route; no process binding or radio toggles. */
internal data class PlanSProgressiveNetwork(val transport:String,val validated:Boolean,private val routeIdentity:Long?=null){
    fun matchesValidatedEpoch(epoch: DefaultNetworkEpochReducer.Snapshot): Boolean =
        validated && epoch.known && routeIdentity != null && routeIdentity == epoch.handle
    fun json()=JSONObject().put("transport",transport).put("validated",validated)
    fun resumeKey():String?=routeIdentity?.takeIf{validated}?.let{ handle->
        java.security.MessageDigest.getInstance("SHA-256").digest("$transport:$handle".toByteArray()).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    companion object{
        fun observe(context:Context):PlanSProgressiveNetwork=runCatching{
            val cm=context.getSystemService(ConnectivityManager::class.java)
            val network=cm?.activeNetwork
            val cap=cm?.getNetworkCapabilities(network)
                ?:return@runCatching PlanSProgressiveNetwork("UNKNOWN",false)
            val transport=when{
                cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN)->"VPN"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)->"WIFI"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)->"CELLULAR"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)->"ETHERNET"
                else->"OTHER"
            }
            PlanSProgressiveNetwork(transport,cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),network?.networkHandle)
        }.getOrDefault(PlanSProgressiveNetwork("UNKNOWN",false))
    }
}

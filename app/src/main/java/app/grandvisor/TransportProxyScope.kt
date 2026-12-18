package app.grandvisor

import android.net.ConnectivityManager

/** OS proxy configuration is part of a controlled transport workload. The
 * actual proxy endpoint/PAC text is never exported. Native eligibility still
 * verifies the per-request ProxySelector, so DIRECT_OS is not a wire claim. */
internal data class TransportProxyScope(val mode:Mode,private val identity:String?) {
    enum class Mode { DIRECT_OS, CONFIGURED, UNKNOWN }
    val comparable:Boolean get()=mode==Mode.DIRECT_OS
    internal fun checkpointIdentity():String=mode.name+":"+identity.orEmpty()
    companion object {
        fun observe(manager:ConnectivityManager?):TransportProxyScope {
            if(manager==null)return TransportProxyScope(Mode.UNKNOWN,null)
            return runCatching {
                val proxy=manager.defaultProxy
                if(proxy==null)TransportProxyScope(Mode.DIRECT_OS,null)
                else TransportProxyScope(Mode.CONFIGURED,PlanVTransportSchedule.digest(proxy.toString().toByteArray()))
            }.getOrDefault(TransportProxyScope(Mode.UNKNOWN,null))
        }
    }
}

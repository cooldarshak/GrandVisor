package app.grandvisor.cast

import app.grandvisor.MapMode
import org.json.JSONObject
import java.util.UUID

/** Internal proof candidate; no user preference or default-route promotion.
 * Only a successfully prepared clear archive relay can activate this channel. */
internal object GoogleTimingExperiment {
    @Volatile var requested = false
}

/** One capability exchange per selected SDK session. The receiver must
 * explicitly advertise an exact version and supported modes before LOAD. */
internal class GoogleTimingNegotiation {
    private var nonce = ""
    private var modes = emptySet<MapMode>()
    var version = 0
        private set
    var overtakes = false
        private set
    fun reset() { nonce = ""; modes = emptySet(); version = 0; overtakes = false }
    fun probe(): JSONObject {
        reset()
        nonce = UUID.randomUUID().toString()
        return JSONObject().put("type","timingHello").put("version",1).put("nonce",nonce)
    }
    fun accept(message: JSONObject): Boolean {
        if (nonce.isEmpty() || message.optString("type") != "timingCapabilities" ||
            message.optString("nonce") != nonce ||
            (message.opt("version") as? Number)?.toDouble() != 1.0) return false
        val values = message.optJSONArray("modes") ?: return false
        if (values.length() !in 1..4 || message.opt("tower") != true ||
            message.opt("drawIdentity") != true || message.opt("clockProbe") != true) return false
        val accepted = (0 until values.length()).mapNotNull { i ->
            (values.opt(i) as? String)?.let { name -> MapMode.entries.firstOrNull { it.name == name } }
        }.toSet()
        if (accepted.size != values.length() || MapMode.OFF !in accepted) return false
        version = 1
        modes = accepted
        overtakes = message.opt("overtakeEvents") == true
        return true
    }
    fun supports(mode: MapMode) = version == 1 && mode in modes
    fun loadDescriptor(mode: MapMode): JSONObject? =
        if (supports(mode)) JSONObject().put("version",version).put("nonce",nonce).put("drawIdentity",true).put("clockProbe",true) else null
}

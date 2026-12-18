package app.grandvisor.cast

import android.net.Uri
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.ManifestProtocol
import app.grandvisor.tiled.CmafHttpReader

/** One authorized Cast session only. No URI, header, parsed metadata or media
 * escapes this owner. Fresh static clear DASH descriptions can be shared
 * between selected audio and captions; live and protected routes always read. */
internal class CastSidecarMetadata(
    private val reader: CmafHttpReader,
    private val canReuse: () -> Boolean = { false },
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : AutoCloseable {
    sealed interface Parsed {
        data class Dash(val manifest: DashManifest) : Parsed
        data class Hls(val playlist: HlsPlaylist) : Parsed
    }
    private data class Entry(val parsed: Parsed.Dash, val expiry: Long)
    private val lock = java.lang.Object()
    private val entries = LinkedHashMap<Uri, Entry>(6, .75f, true)
    private val flights = mutableMapOf<Uri,Any>()
    private var waiting = 0
    private var closed = false
    private sealed interface Admission {
        data class Hit(val parsed:Parsed.Dash):Admission
        data object Leader:Admission
        data object Bypass:Admission
    }
    private fun admission(uri:Uri, cache:Boolean):Admission = synchronized(lock) {
        check(!closed)
        if (!cache || !canReuse()) { entries.clear(); return@synchronized Admission.Bypass }
        var joined:Any?=null
        // Metadata freshness is unknown until the leader returns. Never
        // make a mandatory sidecar depend indefinitely on another read.
        val deadlineNs=System.nanoTime()+500_000_000L
        while (true) {
            check(!closed)
            if (!canReuse()) { entries.clear(); return@synchronized Admission.Bypass }
            val now=nowMs()
            entries.entries.removeAll { it.value.expiry <= now }
            entries[uri]?.let { return@synchronized Admission.Hit(it.parsed) }
            val flight=flights[uri]
            // A waiter joins only the flight it initially encountered. If it
            // completed without an eligible cached result, read independently
            // rather than serializing all no-store or failed requests.
            if(joined != null && flight !== joined) return@synchronized Admission.Bypass
            if(flight == null) {
                if(flights.size >= 6) return@synchronized Admission.Bypass
                flights[uri]=Any()
                return@synchronized Admission.Leader
            }
            if(waiting >= 16) return@synchronized Admission.Bypass
            joined=flight
            val remainingNs=deadlineNs-System.nanoTime()
            if(remainingNs<=0L) return@synchronized Admission.Bypass
            waiting++
            try { lock.wait((remainingNs+999_999L)/1_000_000L) } finally { waiting-- }
        }
        @Suppress("UNREACHABLE_CODE") Admission.Bypass
    }
    fun load(uri: Uri, acceptHls: Boolean): Parsed? {
        val cache = canReuse()
        val admission=admission(uri,cache)
        if(admission is Admission.Hit) return admission.parsed
        try {
        val response = reader.read(uri, 2 * 1024 * 1024, cacheMetadata = cache, trackClearMemory = true)
        try {
            val result = when (ManifestProtocol.fromBody(response.bytes)) {
                ManifestProtocol.HLS -> if (acceptHls) Parsed.Hls(HlsPlaylistParser().parse(response.uri,response.bytes.inputStream())) else null
                ManifestProtocol.DASH -> {
                    val parsed = Parsed.Dash(DashManifestParser().parse(response.uri,response.bytes.inputStream()))
                    // Don't retain DRM declarations. Every source's selected
                    // init, timeline, sample format and protection checks
                    // still run in its own consumer after metadata lookup.
                    val manifest = parsed.manifest
                    val clear = (0 until manifest.periodCount).all { i ->
                        manifest.getPeriod(i).adaptationSets.all { set ->
                            set.representations.all { it.format.drmInitData == null }
                        }
                    }
                    if (cache && canReuse() && clear && !manifest.dynamic &&
                        response.uri == uri && response.metadataTtlMs > 0) synchronized(lock) {
                        check(!closed)
                        val expiry = response.metadataExpiresAtMs
                        if (castMetadataFresh(expiry, nowMs())) {
                            entries[uri] = Entry(parsed,expiry)
                            while(entries.size > 6) entries.remove(entries.keys.first())
                        }
                    }
                    parsed
                }
                else -> if (acceptHls) Parsed.Dash(DashManifestParser().parse(response.uri,response.bytes.inputStream())) else null
            }
            // A read can finish after its Cast owner retired. Never hand a
            // parsed result to a consumer after that owner is closed.
            synchronized(lock) { check(!closed); return result }
        } finally { response.bytes.fill(0); response.closeCharge() }
        } finally {
            if(admission == Admission.Leader) synchronized(lock) { flights.remove(uri);lock.notifyAll() }
        }
    }
    override fun close() = synchronized(lock) { closed = true;entries.clear();lock.notifyAll() }
}

/** Metadata is reusable only inside the original absolute response deadline. */
internal fun castMetadataFresh(expiryMs:Long, nowMs:Long):Boolean = expiryMs > 0 && nowMs < expiryMs

/** Nearest ordered HLS start. Ties choose first original playlist entry,
 * including duplicate starts. */
internal fun nearestCastSegment(size: Int, targetUs: Long, at: (Int)->Long): Int? {
    if(size == 0)return null
    fun lowerBound(target:Long):Int {
        var low=0;var high=size
        while(low<high) {
            val mid=low+(high-low)/2
            if(at(mid)<target)low=mid+1 else high=mid
        }
        return low
    }
    val right=lowerBound(targetUs)
    if(right==0)return 0
    if(right==size)return lowerBound(at(size-1))
    val left=at(right-1)
    val selected=if((targetUs-left).toULong()<=(at(right)-targetUs).toULong())left else at(right)
    return lowerBound(selected)
}

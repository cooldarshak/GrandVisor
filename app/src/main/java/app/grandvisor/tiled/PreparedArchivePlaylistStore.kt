package app.grandvisor.tiled

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** Session-private, bounded preflight HLS bytes. Admission requires an exact
 * already authorized URI, explicit freshness, and a parsed finite playlist
 * or master. No video, key or license response enters this store. */
internal class PreparedArchivePlaylistStore(
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
    private val currentScope: () -> Any? = app.grandvisor.PlanRMediaTransport::metadataCacheScope,
) : AutoCloseable {
    /** Only HLS manifest loaders receive this wrapper, never keys, licenses or media. */
    internal class ManifestNetwork(val atlas: String, val installation: Long, val child: Int, val role: String,
                                   origin: DataSource.Factory) : DataSource.Factory by origin
    internal enum class Result { HIT, NOT_STAGED, EXPIRED, SCOPE_CHANGED, SCOPE_UNAVAILABLE,
        REUSE_DISABLED, UNSUPPORTED_REQUEST, CLOSED }
    internal enum class Admission { STAGED, NO_FRESHNESS, SCOPE_UNAVAILABLE, SCOPE_CHANGED,
        UNSUPPORTED_RESPONSE, REUSE_DISABLED, CAPACITY, CLOSED }
    private data class Entry(val bytes: ByteArray, val expires: Long, val scope: Any)
    internal data class Lookup(val result: Result, val bytes: ByteArray? = null)
    private val entries = LinkedHashMap<Uri, Entry>(16, 0.75f, true)
    private val preferred = LinkedHashSet<Uri>()
    internal val observationId = nextObservationId.incrementAndGet()
    private val observedUris = LinkedHashMap<Uri, Long>(16, 0.75f, true)
    private var nextUriId = 0L

    /** Only called during diagnostics. Opaque per-session IDs correlate a cache decision and
     * a loader open without exporting the authorized URL, its hash, or account headers. */
    @Synchronized fun observationKey(uri: Uri): Long {
        if (closed) return 0L
        observedUris[uri]?.let { return it }
        if (observedUris.size >= 64) observedUris.remove(observedUris.keys.first())
        return (++nextUriId).also { observedUris[uri] = it }
    }
    private var used = 0
    private var closed = false

    fun acquisitionScope(): Any? = if (app.grandvisor.PlanRProduction.reuse) currentScope() else null

    /** A late optional camera must not evict the active programme components just validated. */
    @Synchronized fun prefer(uri: Uri) {
        if (!closed && uri.scheme == "https" && preferred.size < 16) preferred.add(uri)
    }

    /** The deadline starts when received. Validation, parsing and any lock wait consume it. */
    fun remember(uri: Uri, bytes: ByteArray, expiresAtMs: Long, acquisitionScope: Any?): Admission {
        if (!app.grandvisor.PlanRProduction.reuse) return Admission.REUSE_DISABLED
        if (acquisitionScope == null) return Admission.SCOPE_UNAVAILABLE
        if (uri.scheme != "https" || bytes.size !in 1..MAX_ENTRY) return Admission.UNSUPPORTED_RESPONSE
        val scope = currentScope() ?: return Admission.SCOPE_UNAVAILABLE
        if (scope != acquisitionScope) return Admission.SCOPE_CHANGED
        synchronized(this) {
            if (closed) return Admission.CLOSED
            val now = nowMs()
            discard(uri)
            if (expiresAtMs <= now) return Admission.NO_FRESHNESS
            prune(now)
            while (entries.size >= 16 || used + bytes.size > MAX_TOTAL) {
                val evict = entries.keys.firstOrNull { it !in preferred }
                    ?: if (uri in preferred) entries.keys.first() else return Admission.CAPACITY
                discard(evict)
            }
            entries[uri] = Entry(bytes.copyOf(), minOf(expiresAtMs, now + FiniteArchiveMetadataReuse.MAX_TTL), acquisitionScope)
            used += bytes.size
            return Admission.STAGED
        }
    }
    @Synchronized fun forget(uri: Uri) { discard(uri) }
    fun isStaged(uri: Uri): Boolean {
        if (!app.grandvisor.PlanRProduction.reuse) return false
        val scope = currentScope() ?: return false
        return synchronized(this) {
            !closed && entries[uri]?.let { it.scope == scope && nowMs() < it.expires } == true
        }
    }
    private fun discard(uri: Uri) {
        entries.remove(uri)?.let { used -= it.bytes.size; it.bytes.fill(0) }
    }
    private fun prune(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val e = iterator.next()
            if (now >= e.value.expires) {
                used -= e.value.bytes.size
                e.value.bytes.fill(0)
                iterator.remove()
            }
        }
    }
    internal fun lookup(spec: DataSpec): Lookup {
        if (!app.grandvisor.PlanRProduction.reuse) return Lookup(Result.REUSE_DISABLED)
        if (spec.httpMethod != DataSpec.HTTP_METHOD_GET || spec.httpBody != null ||
            spec.uri.scheme != "https" || spec.position != 0L || spec.length != C.LENGTH_UNSET.toLong() ||
            spec.httpRequestHeaders.isNotEmpty()) return Lookup(Result.UNSUPPORTED_REQUEST)
        synchronized(this) {
            if (closed) return Lookup(Result.CLOSED)
            if (!entries.containsKey(spec.uri)) return Lookup(Result.NOT_STAGED)
        }
        val scope = currentScope()
        synchronized(this) {
            if (closed) return Lookup(Result.CLOSED)
            val entry = entries[spec.uri] ?: return Lookup(Result.NOT_STAGED)
            val result = when {
                entry.expires <= nowMs() -> Result.EXPIRED
                scope == null -> Result.SCOPE_UNAVAILABLE
                entry.scope != scope -> Result.SCOPE_CHANGED
                else -> return Lookup(Result.HIT, entry.bytes.copyOf())
            }
            discard(spec.uri)
            return Lookup(result)
        }
    }
    fun factory(network: DataSource.Factory, verifiedOnly: Boolean = false): DataSource.Factory = DataSource.Factory {
        object : DataSource {
            private val listeners = mutableListOf<TransferListener>()
            private var owner: DataSource? = null
            private var cached: ByteArray? = null
            override fun addTransferListener(listener: TransferListener) {
                if (listener !in listeners) { listeners += listener; owner?.addTransferListener(listener) }
            }
            override fun open(dataSpec: DataSpec): Long {
                check(owner == null)
                val lookup = this@PreparedArchivePlaylistStore.lookup(dataSpec)
                val identity = network as? ManifestNetwork
                if (identity != null && app.grandvisor.DiagnosticLogs.recording)
                    android.util.Log.i("PitwallPlayback", "ARCHIVE_PROGRAMME_PLAYLIST_LOOKUP " +
                        "store=$observationId resource=${observationKey(dataSpec.uri)} atlas=${identity.atlas} " +
                        "installation=${identity.installation} child=${identity.child} role=${identity.role} " +
                        "result=${lookup.result} stage=LOADER_OPEN")
                val bytes = lookup.bytes
                if (verifiedOnly && bytes == null) throw java.io.IOException("Verified archive manifest unavailable")
                cached = bytes
                val source = if (bytes == null) network.createDataSource() else ByteArrayDataSource(bytes)
                owner = source
                listeners.forEach(source::addTransferListener)
                try {
                    val size = source.open(dataSpec)
                    if (bytes != null && app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("PitwallPlanS", "S26_PREPARED_PROGRAMME_PLAYLIST_HIT bytes=$size network=false")
                    return size
                } catch (failure: Throwable) {
                    try { close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                    throw failure
                }
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                checkNotNull(owner).read(buffer, offset, length)
            override fun getUri(): Uri? = owner?.uri
            override fun getResponseHeaders(): Map<String, List<String>> = owner?.responseHeaders.orEmpty()
            override fun close() {
                val source = owner
                owner = null
                try { source?.close() } finally { cached?.fill(0); cached = null }
            }
        }
    }
    @Synchronized override fun close() {
        closed = true
        entries.values.forEach { it.bytes.fill(0) }
        entries.clear()
        preferred.clear()
        observedUris.clear()
        used = 0
    }
    companion object {
        private val nextObservationId = java.util.concurrent.atomic.AtomicLong()
        private const val MAX_ENTRY = 512 * 1024
        private const val MAX_TOTAL = 2 * 1024 * 1024
    }
}

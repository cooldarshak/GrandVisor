package app.grandvisor

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import java.io.Writer
import java.util.concurrent.TimeUnit

/** A replay reads only bytes present at registration; appends belong to the live queue. */
internal class ReplayPrefixInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
    init { require(remaining >= 0L) }

    override fun read(): Int {
        if (remaining == 0L) return -1
        val value = `in`.read()
        if (value < 0) throw java.io.EOFException("Live timing replay prefix truncated")
        remaining--
        return value
    }
    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || offset > bytes.size - length)
            throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (remaining == 0L) return -1
        val count = `in`.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
        if (count < 0) throw java.io.EOFException("Live timing replay prefix truncated")
        remaining -= count
        return count
    }
    override fun skip(count: Long): Long {
        if (count <= 0L || remaining == 0L) return 0L
        // FileInputStream.skip may seek past physical EOF. Consume bytes
        // instead so a truncated recorded prefix cannot look complete.
        var left = minOf(count, remaining)
        val requested = left
        val scratch = ByteArray(minOf(left, 8192L).toInt())
        while (left > 0L) {
            val consumed = read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (consumed == 0) { read(); left-- } else left -= consumed
        }
        return requested
    }
    override fun available(): Int = minOf(remaining, `in`.available().toLong()).toInt()
    // A caller must not rewind the underlying file without restoring the
    // exact prefix budget. Replay is intentionally a forward-only stream.
    override fun markSupported() = false
    override fun mark(readlimit: Int) = Unit
    override fun reset(): Unit = throw IOException("Live timing replay prefix is forward-only")
}

/**
 * The one connection to F1's live timing (SignalR over a WebSocket), shared by the viewer and
 * the background recorder, and written to disk as it arrives. Live timing only sends what
 * happens from the moment it's joined, and F1 publishes the session's archive only once it's
 * over, so this recording is the only way to have the cars from before a viewer opened it:
 * with the recorder running from the session's start, all of it.
 *
 * One file, for the session live now. Each line is a topic, its UTC time, whether it's the state
 * on subscribing, and the data. Car speeds aren't kept: they're most of what F1 sends.
 */
object LiveConnection {
    /** One topic's change, or its whole state on subscribing ([opening]). */
    class Message(val topic: String, val data: Any, val utc: Long, val opening: Boolean,
        internal val subscriptionSnapshot:Boolean=opening) {
        // Serialized size is a bounded admission proxy, not a claim about JVM object overhead.
        internal val catchupChars: Long by lazy(LazyThreadSafetyMode.PUBLICATION) {
            topic.length.toLong() + data.toString().length + 32L
        }
    }

    interface Listener {
        fun onMessage(message: Message)
        fun onStatus(status: String?)
        /** Live timing moved on to another session: what was sent before belongs to the last one. */
        fun onSessionChanged()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val client = OkHttpClient.Builder()
        // The hub and negotiation endpoints carry account credentials.
        // A redirect must never forward them or the negotiation cookie.
        .followRedirects(false)
        .followSslRedirects(false)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    // WebSocket has no read timeout on purpose. Negotiation is a finite HTTP
    // request and must never hold recordingLifetime during an endless read.
    private val negotiateClient = LiveTimingNegotiation.client(client)

    // Lifecycle admission never waits for disk IO. One generation owns a
    // FIFO recording worker and a lifetime mutex serializes file replacement.
    @Volatile private var job: Job? = null
    @Volatile private var generation = 0L
    private var users = 0
    private val recordingLifetime = Mutex()
    private class RecordingActor(val owner: Long, val inbox: OrderedLiveRecordingInbox) {
        var committed = 0L // recording worker only
    }
    @Volatile private var recordingActor: RecordingActor? = null
    private var recordingOwner = Long.MIN_VALUE
    private val subscribers = ConcurrentHashMap<Listener, Subscriber>()
    private var recordingBroken = false
    // File state below is accessed only by the recording worker or its joined owner.
    private var writer: Writer? = null
    /** The session the file holds (its folder in F1's archive). */
    private var recordedPath: String? = null
    /** Whether the file has its session's state on subscribing yet. */
    private var stateKept = false
    private var status: String? = null

    /** Subscribed, and the file is the session live now: what a listener is given first. */
    @Volatile private var ready = false

    /** A user of the connection; closing the last one disconnects. */
    class Handle internal constructor() {
        private val open = AtomicBoolean(true)
        fun close() {
            if (open.compareAndSet(true, false)) release()
        }
        fun closeAsync() { scope.launch(Dispatchers.IO) { close() } }
    }

    /** Connects (or joins the connection already up). [token] is used until a newer one is saved. */
    // If dispatch back to the caller is cancelled, retire the acquired
    // reference instead of leaking the connection.
    suspend fun open(context: Context, token: String, userAgent: String): Handle {
        var acquired: Handle? = null
        try {
            return withContext(Dispatchers.IO) {
                acquire(context, token, userAgent).also { acquired = it }
            }
        } catch (error: CancellationException) {
            acquired?.closeAsync()
            throw error
        }
    }

    @Synchronized
    private fun acquire(context: Context, token: String, userAgent: String): Handle {
        users++
        if (job == null) {
            val app = context.applicationContext
            ready = false
            val owner = ++generation
            job = scope.launch(Dispatchers.IO) { run(app, token, userAgent, owner) }
        }
        return Handle()
    }

    private fun release() {
        synchronized(this) {
            users--
            if (users > 0) return
            generation++
            job?.cancel()
            job = null
            ready = false
        }
        // The retired generation drains and closes its own file on IO.
        Log.i(TAG, "disconnected")
    }

    private fun activeSubscribers(owner: Long) =
        subscribers.values.filter { it.owner == owner && !it.invalid.get() }

    private fun retireRecording() {
        activeSubscribers(recordingOwner).forEach { it.sessionChanged() }
        runCatching { writer?.close() }
        writer = null
        recordedPath = null
        recording = null
        stateKept = false
        status = null
        recordingBroken = false
        recordingOwner = Long.MIN_VALUE
    }

    private fun recordingFailed(owner: Long) {
        if (recordingOwner != owner) return
        recordingBroken = true
        if (owner == generation) ready = false
        // The failed buffered write may have left a partial line. Do not
        // publish this prefix as authoritative. Reconnect with a fresh state.
        activeSubscribers(owner).forEach { it.sessionChanged() }
        runCatching { writer?.close() }
        writer = null
        Log.w(TAG, "live recording failed; fresh state required")
    }

    private class Subscriber {
        val queue = LiveCatchupInbox()
        val cursor = LiveDeliveryCursor()
        val invalid = AtomicBoolean(false)
        val moved = AtomicBoolean(false)
        val prefix = AtomicReference<ReplayPrefixInputStream?>(null)
        @Volatile var owner = Long.MIN_VALUE
        fun install(stream: ReplayPrefixInputStream?): Boolean {
            if (invalid.get()) { runCatching { stream?.close() }; return false }
            prefix.set(stream)
            if (invalid.get()) { closePrefix(); return false }
            return true
        }
        fun closePrefix() { runCatching { prefix.getAndSet(null)?.close() } }
        fun message(message: Message) {
            if (!invalid.get() && !queue.offer(LiveCatchupEvent.Data(message), message.catchupChars))
                invalid.set(true)
        }
        fun status(status: String?) {
            if (!invalid.get() && !queue.offer(LiveCatchupEvent.Status(status),
                    (status?.length ?: 0).toLong() + 16L)) invalid.set(true)
        }
        fun sessionChanged() {
            moved.set(true)
            invalid.set(true)
            queue.close(IOException("live timing moved on to another session"))
        }
        fun invalidate() { invalid.set(true);queue.cancel() }
        fun cancel() { invalidate();closePrefix() }
    }

    /** Whether something (the recorder) is keeping the connection up. */
    val connected: Boolean get() = job != null

    /**
     * Gives [listener] everything kept for the session live now, then each message as it comes.
     * Waits for the connection to say which session that is. Call off the main thread: a long
     * session's recording takes a moment to read.
     */
    suspend fun listen(listener: Listener, onReplayComplete: () -> Unit = {}) = withContext(Dispatchers.IO) {
        val subscriber = Subscriber()
        check(subscribers.putIfAbsent(listener, subscriber) == null) { "Duplicate live timing subscription" }
        try {
            var registered = false
            while (!registered) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (subscriber.invalid.get()) throw CancellationException("Live timing listener retired")
                val actor = recordingActor
                if (actor != null && ready) {
                    try {
                        registered = actor.inbox.call(0L) {
                            if (!ready || actor.owner != generation || recordingOwner != actor.owner ||
                                subscriber.invalid.get()) false
                            else {
                                try {
                                    writer?.flush()
                                    val file = recording?.takeIf { it.isFile } ?: throw IOException("Live timing journal disappeared")
                                    val stream = file.let { ReplayPrefixInputStream(FileInputStream(it), it.length()) }
                                    if (actor.owner != generation || !ready) {
                                        runCatching { stream?.close() }
                                        false
                                    } else if (!subscriber.install(stream)) false else {
                                        subscriber.cursor.begin(actor.committed)
                                        subscriber.owner = actor.owner
                                        subscriber.status(status)
                                        true
                                    }
                                } catch (failure: Exception) {
                                    recordingFailed(actor.owner)
                                    throw failure
                                }
                            }
                        }
                    } catch (_: LiveRecordingAdmissionException) {
                        // A full or retiring queue cannot retain an unbounded
                        // backlog of registrations. Retry with cancellation.
                    }
                }
                if (!registered) {
                    listener.onStatus("Connecting to live timing…")
                    delay(250)
                }
            }
            val replayStarted = android.os.SystemClock.elapsedRealtime()
            var lines = 0
            subscriber.prefix.get()?.bufferedReader()?.use { reader ->
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (subscriber.invalid.get()) throw IOException("Live timing replay invalidated; reconnect required")
                    val line = reader.readLine() ?: break
                    parse(line)?.let { listener.onMessage(it); lines++ }
                }
            }
            if (subscriber.invalid.get()) throw IOException("Live timing replay invalidated; reconnect required")
            Log.i(TAG, "listener given $lines kept messages replayMs=${android.os.SystemClock.elapsedRealtime() - replayStarted}")
            onReplayComplete()
            for (entry in subscriber.queue.events) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (subscriber.invalid.get()) throw IOException("Live timing catch-up invalidated; reconnect required")
                try {
                    when (val event = entry.event) {
                        is LiveCatchupEvent.Data -> listener.onMessage(event.message)
                        is LiveCatchupEvent.Status -> listener.onStatus(event.status)
                    }
                } finally { subscriber.queue.consumed(entry) }
            }
        } finally {
            subscribers.remove(listener, subscriber)
            subscriber.cancel()
            // All external callbacks run on the subscriber, never the disk owner.
            if (subscriber.moved.get()) listener.onSessionChanged()
        }
    }

    fun unlisten(listener: Listener) {
        subscribers.remove(listener)?.let { subscriber ->
            subscriber.invalidate()
            scope.launch(Dispatchers.IO){subscriber.closePrefix()}
        }
    }

    private var recording: File? = null

    private suspend fun run(context: Context, firstToken: String, userAgent: String, owner: Long): Unit =
        recordingLifetime.withLock {
            if (owner != generation) return@withLock
            recordingOwner = owner
            ready = false
            recording = File(context.cacheDir, "live/recording.txt")
            val actor = RecordingActor(owner, OrderedLiveRecordingInbox())
            // The worker survives cancellation of the network generation only
            // long enough to drain accepted commands and retire its file.
            val worker = scope.launch(Dispatchers.IO) { actor.inbox.consume() }
            recordingActor = actor
            try {
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    check(worker.isActive) { "Live recording worker retired unexpectedly" }
                    val token = TokenStore.timingToken(context, firstToken)
                    if (token == null) {
                        // The recorder can still be winding down after
                        // sign-out. Never negotiate with its old credential.
                        delay(RECONNECT_MS)
                        continue
                    }
                    try {
                        setStatus("Connecting to live timing…", actor)
                        connectOnce(context, token, userAgent, actor)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Do not expose request URLs, credentials or payloads
                        // from arbitrary transport exceptions.
                        val reason = if (e is LiveRecordingAdmissionException)
                            "Live timing recording overloaded; reconnecting…"
                        else "Live timing dropped; reconnecting…"
                        Log.w(TAG, if (e is LiveRecordingAdmissionException)
                            "live recording admission exceeded bounded budget" else "live timing connection interrupted")
                        try { setStatus(reason, actor) }
                        catch (_: LiveRecordingAdmissionException) { }
                    }
                    delay(RECONNECT_MS)
                }
            } finally {
                if (recordingActor === actor) recordingActor = null
                if (owner == generation) ready = false
                actor.inbox.finish()
                withContext(NonCancellable) {
                    if (withTimeoutOrNull(2_500L) { worker.join(); true } != true) {
                        // An uninterruptible filesystem operation must not permit a
                        // second writer. Drop queued work and keep the lifetime
                        // mutex quarantined until the running owner really exits.
                        actor.inbox.abortPending()
                        worker.cancel()
                        Log.w(TAG, "LIVE_RECORDING_QUARANTINE " + actor.inbox.fields())
                        worker.join()
                    }
                    Log.i(TAG,"LIVE_RECORDING_RETIRE "+actor.inbox.fields())
                    retireRecording()
                }
                synchronized(this@LiveConnection) {
                    // Do not clear a newer generation's connection.
                    if (owner == generation) job = null
                }
            }
        }

    private suspend fun setStatus(text: String?, actor: RecordingActor) = actor.inbox.call(0L) {
        if (actor.owner == generation && recordingOwner == actor.owner) {
            status = text
            activeSubscribers(actor.owner).forEach { it.status(text) }
        }
    }

    /** One connection, until it closes. */
    private suspend fun connectOnce(context: Context, token: String, userAgent: String, actor: RecordingActor): Unit = kotlinx.coroutines.coroutineScope {
        val owner = actor.owner
        val negotiated = negotiate(token, userAgent)
        currentCoroutineContext().ensureActive()
        if (owner != generation) throw CancellationException("Live timing owner replaced")
        if (TokenStore.timingToken(context, token) != token)
            throw IOException("Live timing authorization changed")
        val inbox = LiveFrameInbox()
        // The token goes in the URL too: browsers can't set headers on a WebSocket, so SignalR
        // servers commonly read it from access_token there.
        val request = Request.Builder()
            .url(HUB.toHttpUrl().newBuilder()
                .addQueryParameter("id", negotiated.first)
                .addQueryParameter("access_token", token)
                .build())
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .apply { negotiated.second?.let { header("Cookie", it) } }
            .build()
        val socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"protocol":"json","version":1}""" + RS)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!inbox.offer(text)) webSocket.cancel()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                inbox.close(IOException(response?.let { "HTTP ${it.code}" } ?: "connection failed"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                inbox.close(IOException("closed ($code)"))
            }
        })
        val failed = AtomicBoolean(false)
        val overloaded = AtomicBoolean(false)
        val stateReceived = AtomicBoolean(false)
        val prefs = context.getSharedPreferences("f1mv", Context.MODE_PRIVATE)
        val subscription = LiveOptionalSubscription()
        val optionalEnabled = AtomicBoolean(needsOvertakeTiming(prefs))
        fun requestOvertakes() {
            if (!stateReceived.get() || !optionalEnabled.get()) return
            val id = subscription.begin(android.os.SystemClock.elapsedRealtime()) ?: return
            val request = JSONObject().put("type",1).put("invocationId", id)
                .put("target","Subscribe").put("arguments",JSONArray().put(JSONArray(listOf("OvertakeSeries"))))
            if (!socket.send(request.toString()+RS)) {
                subscription.reply(id, false, android.os.SystemClock.elapsedRealtime())
                Log.w(TAG,"optional overtake subscription unavailable")
            }
        }
        val optionListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "overtakePredictor" || key == "overtakeConfirmed" || key == "smartDirectorMode" || key == null) {
                val enabled = needsOvertakeTiming(prefs)
                optionalEnabled.set(enabled)
                if (!enabled) subscription.withdraw() else requestOvertakes()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(optionListener)
        // Flush commands share the same FIFO as append and registration.
        // A disk failure invalidates subscribers and forces a new snapshot.
        val handshake = launch {
            delay(15_000L)
            if (!stateReceived.get()) {
                inbox.close(IOException("Live timing handshake timeout"))
                socket.cancel()
            }
        }
        val flusher = launch {
            while (true) {
                delay(FLUSH_MS)
                requestOvertakes()
                if (stateReceived.get()) actor.inbox.call(0L) {
                    if (recordingBroken) throw IOException("Live recording invalidated")
                    try {
                        if (recording?.isFile != true) throw IOException("Live timing journal disappeared")
                        writer?.flush()
                    }
                    catch (failure: Exception) { recordingFailed(owner); throw failure }
                }
            }
        }
        try {
            var subscribed = false
            var admitted = 0L
            for (frame in inbox.frames) {
                try {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    for (raw in frame.split(RS)) {
                        if (failed.get()) throw IOException("Live recording failed")
                        if (raw.isBlank()) continue
                        val message = JSONObject(raw)
                        when (message.optInt("type", -1)) {
                            // The handshake's reply is an empty object: now ask for the topics.
                            -1 -> if (!subscribed) {
                                subscribed = true
                                val subscribe = JSONObject()
                                    .put("type", 1)
                                    .put("invocationId", "0")
                                    .put("target", "Subscribe")
                                    .put("arguments", JSONArray().put(JSONArray(TOPICS)))
                                if (!socket.send(subscribe.toString() + RS)) throw IOException("Live timing subscription refused")
                            }
                            // Changes from before the first state are in it.
                            1 -> if (stateReceived.get() && message.optString("target") == "feed") {
                                val args = message.optJSONArray("arguments") ?: continue
                                val data = args.opt(1) ?: continue
                                if(args.optString(0)=="OvertakeSeries"&&!optionalEnabled.get())continue
                                val update = Message(args.optString(0), data, parseUtc(args.optString(2)), false)
                                val sequence = ++admitted
                                // Freeze the journal entry before data becomes visible.
                                // A subscriber may merge nested JSON on another worker.
                                val record = recordLine(update)
                                if (!actor.inbox.offer(update.catchupChars) {
                                    if (!failed.get()) try {
                                        if (record != null) (writer ?: throw IOException("Missing journal writer")).write(record)
                                        actor.committed = sequence
                                        if (owner == generation) activeSubscribers(owner).forEach { subscriber ->
                                            subscriber.cursor.deliver(sequence) { subscriber.message(update) }
                                        }
                                    }
                                    catch (failure: Exception) {
                                        failed.set(true)
                                        recordingFailed(owner)
                                        inbox.close(IOException("Live recording failed"))
                                        socket.cancel()
                                    }
                                }) {
                                    // Previously admitted commands must still drain.
                                    // Do not accept more deltas from this socket.
                                    overloaded.set(true)
                                    socket.cancel()
                                    throw LiveRecordingAdmissionException()
                                }
                                // Admission is the handoff. Readers still replaying a
                                // prefix fill any gap through the ordered worker above.
                                if (owner == generation) activeSubscribers(owner).forEach { subscriber ->
                                    subscriber.cursor.deliver(sequence) { subscriber.message(update) }
                                }
                            }
                            3 -> {
                                val invocation = message.optString("invocationId")
                                if(invocation.startsWith("plan-o-")){
                                    val success = message.optString("error").isEmpty()
                                    if (!subscription.reply(invocation, success, android.os.SystemClock.elapsedRealtime())) continue
                                    if (!success){
                                        Log.i(TAG,"optional overtake topic unavailable; retaining core timing")
                                        continue
                                    }
                                    if(optionalEnabled.get()){
                                        val value=message.optJSONObject("result")?.optJSONObject("OvertakeSeries")
                                            ?.let(OvertakeProvider::normalized)
                                        if(value!=null){
                                            val update=Message("OvertakeSeries",value,System.currentTimeMillis(),true)
                                            actor.inbox.call(update.catchupChars){deliver(update,owner)}
                                        }
                                    }
                                    continue
                                }
                                if (invocation != "0" || stateReceived.get()) continue
                                message.optString("error").takeIf { it.isNotEmpty() }?.let { throw IOException(it) }
                                val state = message.optJSONObject("result") ?: continue
                                Log.i(TAG, "subscribed: " + state.keys().asSequence().joinToString())
                                actor.inbox.call(state.toString().length.toLong() + 32L) {
                                    try {
                                        subscribedTo(state, owner)
                                        admitted = actor.committed
                                    }
                                    catch (failure: Exception) { recordingFailed(owner); throw failure }
                                }
                                stateReceived.set(true)
                                requestOvertakes()
                                setStatus(null, actor)
                            }
                            6 -> socket.send("""{"type":6}""" + RS)
                            7 -> throw IOException(message.optString("error").ifEmpty { "the server closed the connection" })
                        }
                    }
                } finally {
                    // The consumer still owns the frame while JSON parsing and
                    // delivery are in progress; retain its admission budget.
                    inbox.consumed(frame)
                }
            }
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(optionListener)
            handshake.cancel()
            flusher.cancel()
            inbox.cancel()
            socket.cancel()
            if(overloaded.get() && owner==generation){
                ready=false
                // Registration must not replay an apparently continuous prefix
                // before the fresh authoritative subscription snapshot arrives.
                // Existing listeners retire without waiting on disk or callbacks.
                activeSubscribers(owner).forEach{it.sessionChanged()}
            }
        }
    }

    /**
     * The state on subscribing. Carries on the file if it's this session's (the app restarted,
     * or the connection dropped), else starts it afresh.
     */
    // Recording worker only. Prefix registration cannot interleave with
    // the opening snapshot or its session-file transition.
    private fun subscribedTo(state: JSONObject, owner: Long) {
        if (owner != generation || recordingOwner != owner) return
        val path = state.optJSONObject("SessionInfo")?.optString("Path").orEmpty()
        require(path.isNotBlank()&&path.length<=512&&path.none{it=='\n'||it=='\r'||it=='\t'}){"Invalid live session path"}
        val now = System.currentTimeMillis()
        val file = recording ?: throw IOException("Live recording owner missing")
        ready=false
        val transaction=LiveRecordingTransaction(file)
        if(recordedPath==null||recordingBroken){
            writer?.close();writer=null
            transaction.cleanupFresh()
            transaction.recover()
            if(recordedPath==null&&!recordingBroken&&!file.exists())adoptOldRecording(file,path)
            if(file.exists())repairLiveRecordingTail(file)
            val kept=if(file.exists())file.bufferedReader().use{it.readLine()}else null
            recordedPath=kept?.takeIf{it.startsWith(HEADER)}?.removePrefix(HEADER)
            stateKept=recordedPath==path&&file.length()>(HEADER+path+'\n').toByteArray().size
        }
        val fresh=recordedPath!=path||!file.exists()||file.length()==0L||!stateKept
        if(fresh||recordingBroken)activeSubscribers(owner).forEach{it.sessionChanged()}
        writer?.flush();writer?.close();writer=null
        file.parentFile?.mkdirs()
        val opening=fresh
        fun keptSnapshot(out:Writer){
            state.keys().forEach{topic->
                state.opt(topic)?.let{value->
                    if(topic=="OvertakeSeries"){
                        (value as? JSONObject)?.let(OvertakeProvider::normalized)?.let{
                            writeRecord(out,Message(topic,it,now,opening,true))
                        }
                    }else if(topic!="CarData.z"&&topic!="Heartbeat")
                        writeRecord(out,Message(topic,value,now,opening,true))
                }
            }
        }
        if(fresh){
            transaction.fresh(HEADER+path+'\n',::keptSnapshot)
            Log.i(TAG,"recording a new session")
        }else{
            transaction.begin(file.length())
        }
        writer=java.io.BufferedWriter(java.io.FileWriter(file,true))
        if(!fresh){
            try{
                keptSnapshot(requireNotNull(writer))
                writer?.flush()
                transaction.commit()
            }catch(failure:Throwable){
                runCatching{writer?.close()};writer=null
                try{transaction.recover()}catch(rollback:Throwable){failure.addSuppressed(rollback)}
                throw failure
            }
        }
        recordedPath=path;stateKept=true;recordingBroken=false
        // Deliver the complete opening state only AFTER the file commit.
        // No prefix registration or delta can interleave with this command.
        if(owner==generation&&recordingOwner==owner){
            state.keys().forEach{topic->state.opt(topic)?.let{value->
                val message=Message(topic,value,now,opening,true)
                activeSubscribers(owner).forEach{it.message(message)}
            }}
            ready=true
        }
    }
    private fun writeRecord(out:Writer,message:Message){
        out.write(message.topic+'\t'+message.utc+'\t'+(if(message.opening)'1' else if(message.subscriptionSnapshot)'2' else '0')+'\t'+message.data+'\n')
    }

    /**
     * 0.99.1 kept a recording per broadcast, while it was open, in the same lines: one of this
     * session's becomes the recording, so updating mid-session doesn't lose it.
     */
    private fun adoptOldRecording(file: File, path: String) {
        val old = file.parentFile?.listFiles()
            ?.filter { it != file && it.name.endsWith(".txt") && System.currentTimeMillis() - it.lastModified() < 6 * 3_600_000L }
            ?.maxByOrNull { it.lastModified() } ?: return
        runCatching {
            val itsPath = old.bufferedReader().useLines { lines ->
                lines.firstOrNull { it.startsWith("SessionInfo\t") }?.let { parse(it) }
                    ?.let { (it.data as? JSONObject)?.optString("Path") }
            }
            if (itsPath != path) return
            val temporary = File.createTempFile("recording-migration-", ".tmp", file.parentFile)
            try {
                temporary.outputStream().buffered().use { out ->
                    out.write((HEADER + path + '\n').toByteArray())
                    old.inputStream().use { it.copyTo(out) }
                }
                repairLiveRecordingTail(temporary)
                // Same directory: publish only a complete, closed migration.
                java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                Log.i(TAG, "kept 0.99.1 recording (${old.length() / 1024} KB)")
                old.delete()
            } finally { temporary.delete() }
        }.onFailure {
            // Preserve the original file and fail explicitly instead of
            // deleting the only history on a failed migration.
            throw IOException("Live recording migration failed", it)
        }
    }

    private fun recordLine(message: Message): String? {
        val payload = when (message.topic) {
            "CarData.z", "Heartbeat" -> return null
            "OvertakeSeries" -> (message.data as? JSONObject)?.let(OvertakeProvider::normalized) ?: return null
            else -> message.data
        }
        val kind = if (message.opening) '1' else if (message.subscriptionSnapshot) '2' else '0'
        return "${message.topic}\t${message.utc}\t$kind\t$payload\n"
    }

    private fun deliver(message: Message, owner: Long) {
        if (recordingOwner != owner) return
        if (recordingBroken) throw IOException("Live recording invalidated")
        recordLine(message)?.let { (writer ?: throw IOException("Live recording writer unavailable")).write(it) }
        if (owner == generation) activeSubscribers(owner).forEach { it.message(message) }
    }

    /** A kept line back into a message; null for the header or anything unreadable. */
    internal fun parse(line: String): Message? {
        if (line.startsWith(HEADER)) return null
        val parts = line.split('\t', limit = 4)
        if (parts.size < 4) return null
        val text = parts[3]
        val data: Any = runCatching {
            when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> text
            }
        }.getOrNull() ?: return null
        val utc = parts[1].toLongOrNull() ?: return null
        return Message(parts[0], data, utc, parts[2] == "1",parts[2] == "1"||parts[2] == "2")
    }

    /** POST /negotiate: the connection token to open the socket with, and any sticky-session cookie. */
    private suspend fun negotiate(token: String, userAgent: String): Pair<String, String?> {
        val request = Request.Builder()
            .url("$HUB/negotiate?negotiateVersion=1")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", userAgent)
            .post(ByteArray(0).toRequestBody())
            .build()
        return LiveTimingNegotiation.execute(negotiateClient, request)
    }

    private fun parseUtc(text: String): Long =
        timingInstantMs(text) ?: System.currentTimeMillis()

    private const val TAG = "GrandVisorLive"
    private const val HUB = "https://livetiming.formula1.com/signalrcore"
    private const val RS = "\u001e"
    private const val HEADER = "#session\t"
    private val TOPICS = listOf(
        "Heartbeat", "Position.z", "CarData.z", "TimingData", "TimingDataF1", "DriverList", "SessionInfo", "SessionStatus", "RaceControlMessages",
        "TeamRadio", "TimingAppData", "WeatherData", "TrackStatus", "LapCount", "ExtrapolatedClock",
    )
    private const val RECONNECT_MS = 5_000L
    private const val FLUSH_MS = 2_000L
}

/** Bound both item count and queued UTF-16 characters. Overflow explicitly
 * fails the socket; the subscriber reconnects and receives a fresh state.
 * Never silently drop individual SignalR deltas. One consumer owns decoding. */
internal class LiveFrameInbox(private val maxFrames: Int = 128, private val maxChars: Long = 8L * 1024 * 1024) {
    val frames = Channel<String>(maxFrames)
    private var chars = 0L
    private var items = 0
    private var closed = false
    @Synchronized fun offer(frame: String): Boolean {
        if (closed) return false
        if (items >= maxFrames || frame.length.toLong() > maxChars - chars || !frames.trySend(frame).isSuccess) {
            close(IOException("Live timing frame queue exceeded its bounded budget"))
            return false
        }
        chars += frame.length
        items++
        return true
    }
    @Synchronized fun consumed(frame: String) {
        chars = (chars - frame.length).coerceAtLeast(0L)
        items = (items - 1).coerceAtLeast(0)
    }
    @Synchronized fun close(error: IOException) { closed = true; frames.close(error) }
    @Synchronized fun cancel() { closed = true; frames.cancel(); chars = 0L; items = 0 }
}

internal sealed interface LiveCatchupEvent {
    data class Data(val message: LiveConnection.Message) : LiveCatchupEvent
    data class Status(val status: String?) : LiveCatchupEvent
}
internal class LiveCatchupInbox(private val maxItems: Int = 8192, private val maxChars: Long = 4L * 1024 * 1024) {
    internal data class Entry(val event: LiveCatchupEvent, val chars: Long)
    val events = Channel<Entry>(maxItems)
    private var items = 0
    private var chars = 0L
    private var closed = false
    @Synchronized fun offer(event: LiveCatchupEvent, weight: Long): Boolean {
        if (closed) return false
        if (items >= maxItems || weight < 0 || weight > maxChars - chars || !events.trySend(Entry(event, weight)).isSuccess) {
            close(IOException("Live timing catch-up exceeded bounded item/character budget; reconnect required"))
            return false
        }
        chars += weight; items++
        return true
    }
    @Synchronized fun consumed(entry: Entry) {
        chars = (chars - entry.chars).coerceAtLeast(0L); items = (items - 1).coerceAtLeast(0)
    }
    @Synchronized fun close(error: IOException) { closed = true; events.close(error) }
    @Synchronized fun cancel() { closed = true; events.cancel(); chars = 0L; items = 0 }
}

/** One record may be offered on the socket and again after the journal
 * commit. Only the next contiguous sequence reaches each subscriber. */
internal class LiveDeliveryCursor {
    private var delivered = 0L
    @Synchronized fun begin(prefix: Long) { delivered = prefix }
    @Synchronized fun deliver(sequence: Long, accept: () -> Unit) {
        if (sequence != delivered + 1) return
        delivered = sequence
        accept()
    }
}

internal fun needsOvertakeTiming(prefs: android.content.SharedPreferences): Boolean =
    prefs.getBoolean("overtakePredictor", true) || prefs.getBoolean("overtakeConfirmed", true) ||
        prefs.getString("smartDirectorMode", null) in setOf("AUTO", "SHADOW", "SUGGEST")

/** One optional subscription attempt per socket, with stale reply rejection. */
internal class LiveOptionalSubscription {
    private var sequence = 0L
    private var pending: String? = null
    private var subscribed = false
    private var retryAt = 0L

    @Synchronized fun begin(now: Long): String? {
        if (subscribed || now < retryAt) return null
        retryAt = now + 15_000L
        return "plan-o-${++sequence}".also { pending = it }
    }
    @Synchronized fun reply(id: String, success: Boolean, now: Long): Boolean {
        if (pending != id) return false
        pending = null
        subscribed = success
        retryAt = now + 15_000L
        return true
    }
    @Synchronized fun withdraw() {
        pending = null
        subscribed = false
        retryAt = 0L
    }
}

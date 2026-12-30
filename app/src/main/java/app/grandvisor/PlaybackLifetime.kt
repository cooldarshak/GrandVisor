package app.grandvisor

import android.content.Context
import app.grandvisor.tiled.ArchiveRetirementSteps
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Exact main-looper attachment, independent of process playback lifetime.
 * Install the successor before any predecessor cleanup can reenter; the
 * caller must check ownership again after invoking the detached callback. */
internal class ControllerAttachment {
    private data class Entry(val token: Any, val retire: () -> Unit)
    private var current: Entry? = null
    val attached get() = current != null
    fun owns(token: Any): Boolean = current?.token === token
    fun replace(token: Any, retire: () -> Unit): (() -> Unit)? {
        val previous = current
        current = Entry(token, retire)
        return previous?.takeUnless { it.token === token }?.retire
    }
    fun detach(token: Any): Boolean {
        if (!owns(token)) return false
        current = null
        return true
    }
    fun clear(): (() -> Unit)? = current?.retire.also { current = null }
}

/** Main-looper process owner, retained only for an explicitly active Cast.
 * The service and private presentation have no Activity or Activity scope.
 * Controller callbacks are cleared on detach. Non-Cast playback still retires
 * when the controller is destroyed; task removal/service stop retires Cast. */
internal object PlaybackLifetime {
    private var current: Owner? = null
    fun attach(context: Context, token: Any, browserIdentity: () -> Pair<String, String>,
        login: () -> Unit, secure: () -> Boolean, retireController: () -> Unit = {}): Owner {
        val existing = current
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val owner = existing ?: browserIdentity().let { (userAgent, chromeMajor) ->
            Owner(context.applicationContext, userAgent, chromeMajor).also { current = it }
        }
        try { owner.attach(token, login, secure, retireController) }
        catch (failure: Throwable) {
            // A failed attach must never retire a controller that reentered
            // attach while its predecessor's local cleanup was running.
            try {
                if (owner.ownsController(token)) detach(owner, token)
                else if (existing == null && !owner.attached) retire(owner)
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallStartup",
            "ownerAttach=${if (existing == null) "created" else "reused"} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        return owner
    }
    fun detach(owner: Owner, token: Any) {
        if (current !== owner || !owner.detach(token)) return
        if (!owner.attached && !owner.app.retainForCast()) retire(owner)
    }
    fun stopFromService(): Boolean {
        val owner = current ?: return false
        val cleanup=ArchiveRetirementSteps()
        cleanup.run { owner.app.stopFullSceneCast() }
        cleanup.run { if (!owner.attached) retire(owner) }
        cleanup.finish()
        return true
    }
    fun serviceRetired() {
        val owner = current ?: return
        if (!owner.attached) retire(owner)
    }
    private fun retire(owner: Owner) {
        if (current !== owner) return
        current = null
        owner.close()
    }

    internal class Owner(context: Context, userAgent: String, chromeMajor: String) : AutoCloseable {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val controller = ControllerAttachment()
        private var controllerVisible = false
        private var login: (() -> Unit)? = null
        private var started = false
        private var castWatchdog: Job? = null
        val attached get() = controller.attached
        fun ownsController(token: Any): Boolean = controller.owns(token)
        val app = AppState(context, scope, userAgent, chromeMajor) { login?.invoke() }
        private val application = context.applicationContext
        private var castContext: CastContext? = null
        private var initialising = false
        private var castStart: Job? = null
        private var closed = false
        // Let the controller draw before invoking Play Services. Its entry
        // point requires main, even though module loading uses an executor.
        private fun scheduleCast() {
            if (closed || !attached || !controllerVisible || initialising ||
                castContext != null || castStart?.isActive == true) return
            castStart = scope.launch {
                kotlinx.coroutines.android.awaitFrame()
                kotlinx.coroutines.yield()
                if (controllerVisible) initializeCast()
            }
        }
        private fun initializeCast() {
            if (closed || initialising || castContext != null || !attached) return
            initialising = true
            try {
                // Invoke on main. Cast's own asynchronous API does the module
                // load on IO and posts its completion back to main.
                CastContext.getSharedInstance(application, Dispatchers.IO.asExecutor()).addOnCompleteListener { task ->
                    initialising = false
                    if (closed || !attached || !task.isSuccessful) return@addOnCompleteListener
                    val ready = task.result ?: return@addOnCompleteListener
                    try {
                        ready.sessionManager.addSessionManagerListener(castSessionListener, CastSession::class.java)
                    } catch (_: Exception) { return@addOnCompleteListener }
                    castContext = ready
                    app.updateGoogleCastAvailability(true)
                    if (!closed && attached) refreshCastSession()
                }
            } catch (_: Exception) {
                initialising = false
            }
        }
    private val castSessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) = app.onGoogleCastSessionStarting(session)
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            app.onGoogleCastSessionStarted(session)
            reconcileCastWatchdog()
        }
        override fun onSessionStartFailed(session: CastSession, error: Int) = app.onGoogleCastStartFailed(session, error)
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionEnded(session: CastSession, error: Int) {
            app.onGoogleCastSessionEnded(session)
            reconcileCastWatchdog()
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            app.onGoogleCastSessionAvailable(session)
            reconcileCastWatchdog()
        }
        override fun onSessionResumeFailed(session: CastSession, error: Int) = app.onGoogleCastResumeFailed(session, error)
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
    }

        fun attach(token: Any, login: () -> Unit, secure: () -> Boolean, retireController: () -> Unit) {
            val retirePrevious = controller.replace(token, retireController)
            controllerVisible = false
            this.login = login
            app.attachControllerSecurity(secure)
            // Retire the detached controller's presentation/media session
            // before the new Activity creates its own local route resources.
            // The old callback never owns the shared player after replace().
            retirePrevious?.invoke()
            if (!ownsController(token)) return
            if (!started) {
                started = true
                app.updateGoogleCastAvailability(false)
                app.restore()
                app.updater.checkOnLaunch()
            }
            reconcileCastWatchdog()
        }
        fun setControllerVisible(token: Any, visible: Boolean) {
            if (ownsController(token)) {
                controllerVisible = visible
                if (visible) scheduleCast() else castStart?.cancel()
                reconcileCastWatchdog()
            }
        }
        private fun reconcileCastWatchdog() {
            val needed = !controllerVisible && app.retainForCast()
            if (!needed) {
                castWatchdog?.cancel()
                castWatchdog = null
            } else if (castWatchdog?.isActive != true) {
                castWatchdog = scope.launch {
                    while (!controllerVisible && app.retainForCast()) {
                        delay(500L)
                        if (closed || controllerVisible || !app.retainForCast()) break
                        // Private baked presentation has its own tick; remote
                        // routes still need a clock when the Activity is stopped.
                        if (app.bakedCastSession == null) app.syncTick()
                        if (DiagnosticLogs.recording) app.logPlaybackSample()
                    }
                    castWatchdog = null
                }
            }
        }
        fun detach(token: Any): Boolean {
            if (!controller.detach(token)) return false
            controllerVisible = false
            login = null
            app.detachControllerSecurity()
            reconcileCastWatchdog()
            return true
        }
        fun refreshCastSession() {
            if (closed || !attached) return
            DefaultNetworkEpoch.configure(application)
            scheduleCast()
            castContext?.sessionManager?.currentCastSession?.let(app::onGoogleCastSessionAvailable)
        }
        override fun close() {
            if (closed) return
            closed = true
            val retireController = controller.clear()
            controllerVisible = false
            castWatchdog?.cancel(); castWatchdog = null
            login = null
            val cleanup=ArchiveRetirementSteps()
            cleanup.run { retireController?.invoke() }
            cleanup.run { app.detachControllerSecurity() }
            cleanup.run { castContext?.sessionManager?.removeSessionManagerListener(castSessionListener, CastSession::class.java) }
            cleanup.run { app.stopAll() }
            cleanup.run { app.close() }
            cleanup.run { scope.cancel() }
            cleanup.finish()
        }
    }
}

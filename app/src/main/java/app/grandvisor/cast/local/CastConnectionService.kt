package app.grandvisor.cast.local

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.grandvisor.MainActivity
import app.grandvisor.R

/** Keeps an explicitly selected Cast sender's CPU/network alive. Media ownership
 * remains with the playback coordinator until an independent producer is installed. */
class CastConnectionService : Service() {
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private val owner = Any()
    private var foregroundReady = false
    private fun notification(generation: Long?): android.app.Notification {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "TV casting", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 40, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_pip_play)
            .setContentTitle("GrandVisor TV casting").setContentText("Keeping the TV connection and phone controls available")
            .setContentIntent(open).setOngoing(true).setSilent(true)
        if(generation!=null) {
            // Intent identity includes the generation, so a stale notification
            // cannot stop a replacement session even if its extras are reused.
            val stop = PendingIntent.getService(this, 41, Intent(this, CastConnectionService::class.java)
                .setAction(STOP).setData(android.net.Uri.parse("pitwall-cast://stop/$generation"))
                .putExtra(GENERATION,generation), PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(0,"Stop casting",stop)
        }
        return builder.build()
    }
    override fun onCreate() {
        super.onCreate()
        try {
            startForeground(ID, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            foregroundReady = true
        } catch (error: RuntimeException) {
            android.util.Log.w("PitwallCast", "CAST_BACKGROUND_FOREGROUND_FAILED type=${error.javaClass.simpleName}")
            stopSelf()
            return
        }
        // Each optional lock has independent ownership. A permission/vendor
        // failure must not leak the other lock or crash the whole service.
        runCatching {
            cpu = getSystemService(PowerManager::class.java).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "Pitwall:TVConnection")
            cpu?.setReferenceCounted(false)
            cpu?.acquire()
        }.onFailure { android.util.Log.w("PitwallCast", "CAST_CPU_LOCK_FAILED type=${it.javaClass.simpleName}") }
        @Suppress("DEPRECATION")
        runCatching {
            wifi = applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Pitwall:TVConnection")
            wifi?.setReferenceCounted(false)
            wifi?.acquire()
        }.onFailure { android.util.Log.w("PitwallCast", "CAST_WIFI_LOCK_FAILED type=${it.javaClass.simpleName}") }
        android.util.Log.i("PitwallCast", "CAST_BACKGROUND_SERVICE_STARTED cpuHeld=${cpu?.isHeld == true} wifiHeld=${wifi?.isHeld == true}")
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (!lifecycle.stopOwned(owner,intent.getLongExtra(GENERATION,-1L))) {
                if(!lifecycle.owns(owner)) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            if (!app.grandvisor.PlaybackLifetime.stopFromService())
                sendBroadcast(Intent(STOP_CONNECTION).setPackage(packageName))
            stopSelfResult(startId)
        } else if (intent == null || !foregroundReady ||
            !lifecycle.claim(intent.getLongExtra(GENERATION, -1L), owner)) {
            if (intent != null && !foregroundReady)
                lifecycle.failed(intent.getLongExtra(GENERATION, -1L))
            if (!lifecycle.owns(owner)) stopSelfResult(startId)
        } else {
            runCatching { getSystemService(NotificationManager::class.java).notify(ID,notification(intent.getLongExtra(GENERATION,-1L))) }
                .onFailure { android.util.Log.w("PitwallCast","CAST_NOTIFICATION_UPDATE_FAILED") }
        }
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        try {
            val wifiRetired = runCatching { if (wifi?.isHeld == true) wifi?.release(); wifi?.isHeld != true }.getOrDefault(false)
            wifi = null
            val cpuRetired = runCatching { if (cpu?.isHeld == true) cpu?.release(); cpu?.isHeld != true }.getOrDefault(false)
            cpu = null
            val foregroundRetired = runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }.isSuccess
            if (app.grandvisor.BuildConfig.DEBUG && foregroundReady && wifiRetired && cpuRetired && foregroundRetired)
                verifiedRetirementsForProof++
            android.util.Log.i("PitwallCast", "CAST_BACKGROUND_SERVICE_STOPPED")
            if (lifecycle.destroy(owner)) app.grandvisor.PlaybackLifetime.serviceRetired()
        } finally { super.onDestroy() }
    }
    companion object {
        const val STOP_CONNECTION = "app.grandvisor.STOP_LOCAL_CAST"
        private const val STOP = "app.grandvisor.cast.STOP_CONNECTION_SERVICE"
        private const val CHANNEL = "tv-casting"
        private const val ID = 41
        private const val GENERATION = "app.grandvisor.cast.SERVICE_GENERATION"
        private val lifecycle = CastServiceLifecycleGate()
        // Call from the activity owner. A relay replacement must not repeatedly
        // request an FGS start from a background callback on Android 12+.
        @Synchronized fun start(context: Context) {
            val now = android.os.SystemClock.elapsedRealtime()
            val generation = lifecycle.request(now) ?: return
            try {
                ContextCompat.startForegroundService(context, Intent(context, CastConnectionService::class.java)
                    .putExtra(GENERATION, generation))
            } catch (error: RuntimeException) {
                lifecycle.failed(generation)
                throw error
            }
        }
        @Volatile private var verifiedRetirementsForProof = 0L
        internal fun retirementCountForProof(): Long {
            check(app.grandvisor.BuildConfig.DEBUG)
            return verifiedRetirementsForProof
        }
        internal fun activeGenerationForProof(): Long? {
            check(app.grandvisor.BuildConfig.DEBUG)
            return lifecycle.activeGenerationForProof()
        }
        @Synchronized fun stop(context: Context) {
            lifecycle.stop()
            context.stopService(Intent(context, CastConnectionService::class.java))
        }
    }
}

/** Tracks desired generation independently from Android service instance lifetime.
 * All mutations are serialized; stale destruction must not retire a newer Cast. */
internal class CastServiceLifecycleGate {
    private var sequence = 0L
    private var pending: Long? = null
    private var pendingAt = -1L
    private var activeOwner: Any? = null
    private var activeGeneration: Long? = null
    @Synchronized fun request(now: Long): Long? {
        if (activeOwner != null || pending != null && now - pendingAt in 0L..5_000L) return null
        return (++sequence).also { pending = it; pendingAt = now }
    }
    @Synchronized fun claim(generation: Long, owner: Any): Boolean {
        if (generation != pending) return false
        pending = null
        activeOwner = owner
        activeGeneration = generation
        return true
    }
    @Synchronized fun owns(owner: Any): Boolean = activeOwner === owner
    @Synchronized internal fun activeGenerationForProof(): Long? = activeGeneration
    @Synchronized fun failed(generation: Long) { if (generation == pending) pending = null }
    @Synchronized fun stop() { pending = null; activeOwner = null; activeGeneration = null }
    @Synchronized fun stopOwned(owner:Any,generation:Long):Boolean {
        if(activeOwner!==owner || activeGeneration!=generation) return false
        stop()
        return true
    }
    @Synchronized fun destroy(owner: Any): Boolean {
        if (activeOwner === owner) { activeOwner = null; activeGeneration = null }
        return activeOwner == null && pending == null
    }
}

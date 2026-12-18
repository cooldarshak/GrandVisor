package app.grandvisor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val ENABLED = "thermalPlaybackAdaptation"
private const val GENERATION = "thermalPolicyGenerationNs"
private const val CALLBACK = "policyReply"

/** Always served in the preference writer process, including a cold process start. */
class PlaybackPolicyRequest : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val reply = intent.getParcelableExtra<ResultReceiver>(CALLBACK) ?: return
        VideoThermalBudget.loadPreference(context)
        val current = VideoThermalBudget.policy
        reply.send(1, Bundle().apply {
            putBoolean(ENABLED, current.enabled)
            putLong(GENERATION, current.generationNs)
        })
    }
}

/** Register for changes first. The reply closes the launch/recreation gap.
 * Both callbacks run on the worker process main looper. Only its campaign thread waits. */
internal class ReplayPolicy : BroadcastReceiver() {
    @Volatile var snapshot = VideoThermalBudget.Policy(true, -1L)
        private set
    private val ready = CountDownLatch(1)

    fun request(context: Context) {
        val callback = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                if (code == 1 && accept(data)) ready.countDown()
            }
        }
        context.sendBroadcast(Intent(context, PlaybackPolicyRequest::class.java).putExtra(CALLBACK, callback))
    }

    fun awaitReady(timeoutMs: Long) = ready.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == VideoThermalBudget.POLICY_CHANGED) accept(intent.extras)
    }

    @Suppress("DEPRECATION")
    private fun accept(data: Bundle?): Boolean {
        val enabled = data?.get(ENABLED) as? Boolean ?: return false
        val generation = data.get(GENERATION) as? Long ?: return false
        if (generation < 0) return false
        if (generation > snapshot.generationNs) snapshot = VideoThermalBudget.Policy(enabled, generation)
        return true
    }
}

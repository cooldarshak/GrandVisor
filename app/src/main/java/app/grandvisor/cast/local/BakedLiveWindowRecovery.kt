package app.grandvisor.cast.local

import androidx.media3.common.PlaybackException

internal fun shouldRecoverBakedLiveWindow(errorCode: Int, baked: Boolean, alreadyAttempted: Boolean): Boolean =
    baked && !alreadyAttempted && errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW

/** One recovery per READY cycle, max three per rolling minute. A bad
 * window cannot repeatedly seek/prepare in a tight loop. */
internal class BakedLiveWindowRecoveryBudget {
    private var attempted = false
    private var inReady=false
    private var lastNow=-1L
    private val recoveryTimes = ArrayDeque<Long>(3)
    fun tryRecover(error: Int, baked: Boolean, nowMs: Long): Boolean {
        if (nowMs<0||nowMs<lastNow)return false
        lastNow=nowMs
        if (!shouldRecoverBakedLiveWindow(error, baked, attempted)) return false
        while (recoveryTimes.isNotEmpty() && nowMs - recoveryTimes.first() >= 60_000L)
            recoveryTimes.removeFirst()
        if (recoveryTimes.size >= 3 || recoveryTimes.lastOrNull()?.let { nowMs - it < 5_000L } == true) return false
        recoveryTimes.addLast(nowMs)
        attempted = true
        return true
    }
    fun ready() { if(!inReady){inReady=true;attempted=false} }
    fun notReady(){inReady=false}
}

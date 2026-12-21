package app.grandvisor.scene

import android.content.Context
import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.DefaultMediaCodecAdapterFactory
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import app.grandvisor.DiagnosticLogs
import java.util.concurrent.atomic.AtomicLong

/**
 * Media3 1.11.1 shuts down AsynchronousMediaCodecCallback before it releases
 * MediaCodec. Native posts during release then target a dead looper (#27 AAC).
 * Supply one thread per adapter. Honor shutdown at the end of release, when
 * the native producer has been disconnected. No waits on the UI thread.
 */
@OptIn(UnstableApi::class)
internal class OwnedCodecAdapterFactory(
    private val context: Context,
    private val fallback: MediaCodecAdapter.Factory,
    private val audio: Boolean,
    private val onNewCodec: () -> Unit = {},
    private val directTerminal: () -> Boolean = { false },
) : MediaCodecAdapter.Factory {
    private companion object {
        val serial = AtomicLong()
        const val CALLBACK_DRAIN_MS = 100L
    }

    private class CallbackThread(name: String, priority: Int) : HandlerThread(name, priority) {
        // The only owner is the enclosing adapter. Its finally block also
        // covers failed creation before Media3 reaches its initialized state.
        @Volatile var quitDeferred = false
            private set

        override fun quit(): Boolean {
            quitDeferred = true
            return isAlive
        }
        override fun quitSafely() = quit()
        private fun finishDrain() = super.quitSafely()

        // Codec2 can still post from its native release worker after release()
        // returns (#40 AVC posted 4 ms later). Ownership has already been
        // revoked. Keep only the callback looper, never the codec or Surface.
        fun drain(onQuitRequested: ((Boolean) -> Unit)?) {
            val activeLooper = looper
            if (activeLooper == null) {
                onQuitRequested?.invoke(false)
                return
            }
            if (!Handler(activeLooper).postDelayed({
                    finishDrain()
                    onQuitRequested?.invoke(true)
                }, CALLBACK_DRAIN_MS)) {
                finishDrain()
                onQuitRequested?.invoke(false)
            }
        }
    }

    override fun createAdapter(configuration: MediaCodecAdapter.Configuration): MediaCodecAdapter {
        if (configuration.crypto != null || configuration.codecInfo.secure ||
            configuration.format.drmInitData != null) return fallback.createAdapter(configuration)
        val generation = serial.incrementAndGet()
        val role = if (audio) "audio" else "video"
        val priority = if (audio) Process.THREAD_PRIORITY_AUDIO else Process.THREAD_PRIORITY_DEFAULT
        val callback = CallbackThread("GV-$role-cb-$generation", priority)
        val queue = HandlerThread("GV-$role-in-$generation", priority)
        val factory = DefaultMediaCodecAdapterFactory(context, { callback }, { queue })
        val ownership = CodecOutputOwnership()
        val surfaceId = configuration.surface?.let(System::identityHashCode) ?: -1
        fun drain(onQuitRequested: ((Boolean) -> Unit)? = null) {
            if (callback.isAlive) callback.drain(onQuitRequested) else onQuitRequested?.invoke(false)
            // Media3 normally stops its input worker on its own. Cover
            // partially initialized adapters too.
            if (queue.isAlive) queue.quitSafely()
        }
        val adapter = try {
            factory.createAdapter(configuration)
        } catch (failed: Throwable) {
            drain()
            throw failed
        }
        try {
            onNewCodec()
        } catch (failed: Throwable) {
            ownership.beginRelease()
            try {
                adapter.release()
            } catch (cleanup: Throwable) {
                if (cleanup !== failed) failed.addSuppressed(cleanup)
            } finally {
                drain()
            }
            throw failed
        }
        if (DiagnosticLogs.recording) Log.i("PitwallPlayback",
            "CODEC_OWNER_STARTED generation=$generation role=$role codec=${configuration.codecInfo.name} surfaceId=$surfaceId")
        return object : ForwardingMediaCodecAdapter(adapter) {
            override fun registerOnBufferAvailableListener(listener: MediaCodecAdapter.OnBufferAvailableListener): Boolean =
                super.registerOnBufferAvailableListener(object : MediaCodecAdapter.OnBufferAvailableListener {
                    override fun onInputBufferAvailable() {
                        if (ownership.acceptsBufferCallback()) listener.onInputBufferAvailable()
                    }
                    override fun onOutputBufferAvailable() {
                        if (ownership.acceptsBufferCallback()) listener.onOutputBufferAvailable()
                    }
                })

            override fun setOnFrameRenderedListener(listener: MediaCodecAdapter.OnFrameRenderedListener, handler: Handler) {
                val registration = ownership.replaceFrameListener()
                super.setOnFrameRenderedListener({ codec, pts, nano ->
                    if (ownership.acceptsFrameListener(registration)) listener.onFrameRendered(codec, pts, nano)
                }, handler)
            }

            // A failed flush or return can revoke an index without an
            // acknowledgement. Do not issue any manual terminal returns
            // from this generation if ownership has ever been uncertain.
            private inline fun <T> outputCall(call: () -> T): T = try {
                call()
            } catch (failure: RuntimeException) {
                ownership.invalidateOutput()
                throw failure
            }

            override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int =
                outputCall { adapter.dequeueOutputBufferIndex(bufferInfo) }.also { ownership.acquired(it) }

            private fun mayReturn(index: Int): Boolean {
                if (ownership.returnOnce(index)) return true
                Log.w("PitwallPlayback","CODEC_OWNER_INVALID_RETURN generation=$generation role=$role index=$index")
                return false
            }

            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                if (mayReturn(index)) outputCall { adapter.releaseOutputBuffer(index, render) }
            }

            override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
                if (mayReturn(index)) outputCall { adapter.releaseOutputBuffer(index, renderTimeStampNs) }
            }

            override fun flush() {
                outputCall { adapter.flush() }
                ownership.flushed()
            }

            override fun release() {
                if (!ownership.beginRelease()) return
                val outstanding = ownership.outstanding
                var released = false
                if (DiagnosticLogs.recording) Log.i("PitwallPlayback",
                    "CODEC_OWNER_RELEASING generation=$generation role=$role surfaceId=$surfaceId " +
                        "outstanding=$outstanding peakOutstanding=${ownership.peakOutstanding} outputFault=${ownership.outputFault}")
                try {
                    try {
                        // A terminal replay cannot present the held output.
                        // Relinquish the validated video lease before Android
                        // migrates its queue. No surface switch, flush or wait.
                        ownership.discardTerminalOutputs(!audio && surfaceId != -1 && directTerminal()) { index ->
                            adapter.releaseOutputBuffer(index, false)
                        }
                    } catch (failure: RuntimeException) {
                        Log.w("PitwallPlayback", "CODEC_OWNER_DISCARD_FAILED generation=$generation " +
                            "role=$role type=${failure.javaClass.simpleName}")
                    } finally {
                        super.release()
                        released = true
                    }
                } finally {
                    if (DiagnosticLogs.recording) {
                        val finishedNs = System.nanoTime()
                        val buffersAtRelease = ownership.retiredBufferCallbacks
                        val framesAtRelease = ownership.retiredFrameCallbacks
                        drain { windowRan ->
                            // This measures only adapter callbacks seen by the
                            // fence, including those arriving after release.
                            // Vendor BufferQueue slots belong to another ledger.
                            Log.i("PitwallPlayback", "CODEC_OWNER_CALLBACK_DRAIN generation=$generation role=$role " +
                                "windowRan=$windowRan elapsedUs=${(System.nanoTime() - finishedNs) / 1000L} " +
                                "bufferCallbacksAfterRelease=${ownership.retiredBufferCallbacks - buffersAtRelease} " +
                                "frameCallbacksAfterRelease=${ownership.retiredFrameCallbacks - framesAtRelease} nativeSlots=UNOBSERVED")
                        }
                    } else drain()
                    if (DiagnosticLogs.recording || ownership.violations != 0 || !released) Log.i("PitwallPlayback",
                        "CODEC_OWNER_RETIRED generation=$generation role=$role surfaceId=$surfaceId " +
                            "flushes=${ownership.flushes} reclaimedByCodec=${ownership.outstanding} " +
                            "discardedAtRelease=${outstanding - ownership.outstanding} quitDeferred=${callback.quitDeferred} " +
                            "staleFrameCallbacksAtRelease=${ownership.rejectedFrameCallbacks} " +
                            "leaseViolations=${ownership.violations} released=$released nativeSlots=UNOBSERVED")
                }
            }
        }
    }
}

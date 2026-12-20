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
) : MediaCodecAdapter.Factory {
    private companion object {
        val serial = AtomicLong()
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
        fun drain() = super.quitSafely()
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
        fun drain() {
            if (callback.isAlive) callback.drain()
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
                        if (ownership.acceptsCallbacks) listener.onInputBufferAvailable()
                    }
                    override fun onOutputBufferAvailable() {
                        if (ownership.acceptsCallbacks) listener.onOutputBufferAvailable()
                    }
                })

            override fun setOnFrameRenderedListener(listener: MediaCodecAdapter.OnFrameRenderedListener, handler: Handler) {
                super.setOnFrameRenderedListener({ codec, pts, nano ->
                    if (ownership.acceptsCallbacks) listener.onFrameRendered(codec, pts, nano)
                }, handler)
            }

            override fun dequeueOutputBufferIndex(bufferInfo: MediaCodec.BufferInfo): Int =
                super.dequeueOutputBufferIndex(bufferInfo).also { ownership.acquired(it) }

            private fun mayReturn(index: Int): Boolean {
                if (ownership.returnOnce(index)) return true
                Log.w("PitwallPlayback","CODEC_OWNER_INVALID_RETURN generation=$generation role=$role index=$index")
                return false
            }

            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                if (mayReturn(index)) super.releaseOutputBuffer(index, render)
            }

            override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
                if (mayReturn(index)) super.releaseOutputBuffer(index, renderTimeStampNs)
            }

            override fun flush() {
                super.flush()
                ownership.flushed()
            }

            override fun release() {
                if (!ownership.beginRelease()) return
                val outstanding = ownership.outstanding
                var released = false
                try {
                    // Android reclaims outstanding client leases on release.
                    // Never return a codec index again to silence a native
                    // BufferQueue warning (a different ownership domain).
                    super.release()
                    released = true
                } finally {
                    drain()
                    if (DiagnosticLogs.recording || ownership.violations != 0 || !released) Log.i("PitwallPlayback",
                        "CODEC_OWNER_RETIRED generation=$generation role=$role surfaceId=$surfaceId " +
                            "flushes=${ownership.flushes} reclaimedByCodec=$outstanding quitDeferred=${callback.quitDeferred} " +
                            "leaseViolations=${ownership.violations} released=$released nativeSlots=UNOBSERVED")
                }
            }
        }
    }
}

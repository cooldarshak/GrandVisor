package app.grandvisor

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import java.util.ArrayDeque

/** Scope is one clear, hardware HEVC renderer. Never touch an audio or secure input.
 * The normal IDR is already claimed in Media3. Bridge only its preceding GOP. */
@OptIn(UnstableApi::class)
internal class CatchUpCodecAdapter(
    private val delegate:MediaCodecAdapter,
    private val window: ArchiveCameraReadAhead,
    private val capabilities:MediaCodecInfo.VideoCapabilities?,
) : ForwardingMediaCodecAdapter(delegate) {
    private class Output(val index:Int,val info:MediaCodec.BufferInfo)
    private val ready=ArrayDeque<Output>()
    private val held = RendererHeldPicture()
    private val hidden=HashSet<Long>()
    private val history=PictureHistory()
    private val bursts=RecoveryBurstRate()
    private var checked:CatchUpRequest?=null
    private var rate=0.0
    private var active:Run?=null
    private var barrier=0

    private class Run(val request:CatchUpRequest,val data:RecoveryPictures,
                      val base:Long,val prefix:List<Int>,var next:Int) {
        var sent=0
        val shift=base-data.startUs
        val startNs=System.nanoTime()
        val revealUs=base+next*RecoveryPictures.STEP
        val endUs=base+RecoveryPictures.GROUP_US
        var first=false
        var observed=false
        var watch=true
    }

    // Poll immediately available output only. Media3 may still own the last
    // dequeued frame when it asks for more input. Count newly available frames
    // then too, always preserving output order and format/EOS barriers.
    private fun sampleReserve(request:CatchUpRequest?, limit:Int = RecoveryPictures.DEFAULT_READY) {
        if (request?.plan!=null && active==null && request.savedUs==0L && barrier==0 &&
            (ready.peekLast()?.info?.flags ?: 0) and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0 &&
            window.advancing && window.offsetUs>=0 && request.swapUs<0 &&
            window.rendererUs-window.offsetUs < request.cutUs-RecoveryPictures.MIN_GAIN_US) {
            while (ready.size<limit) {
                val info=MediaCodec.BufferInfo()
                val index=delegate.dequeueOutputBufferIndex(info)
                if(index<0) {
                    if(index!=MediaCodec.INFO_TRY_AGAIN_LATER)barrier=index
                    break
                }
                ready.addLast(Output(index,info))
                if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)break
            }
            request.maxReady=maxOf(request.maxReady,ready.size)
            if(ready.size<RecoveryPictures.MIN_FRAMES) request.outcome="RESERVE_SHORT"
        }
    }

    /** The renderer may still be consuming the old reserve. Poll the
     * replacement now, rather than measuring the time to drain that FIFO.
     * Keep all visible output in order, including any late incumbent.
     * Never grant a receipt until Media3 actually dequeues that frame. */
    private fun observeBurst(run: Run, info: MediaCodec.BufferInfo) {
        if (run.observed || !run.watch || info.presentationTimeUs < run.revealUs) return
        run.observed = true
        if (info.presentationTimeUs != run.revealUs || info.size <= 0 ||
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() != 0 ||
            run.sent != run.prefix.size || !window.advancing || window.offsetUs != run.shift) return
        val now = System.nanoTime()
        val elapsed = now - run.startNs
        val source = run.request.source
        val observed = bursts.observe(source.codedWidth, source.codedHeight, run.sent, elapsed, now)
        if (DiagnosticLogs.recording) android.util.Log.i("PitwallPlanT",
            "A7_DECODER_BURST units=${run.sent} elapsedUs=${elapsed/1000L} observedFps=$observed " +
                "coded=${source.codedWidth}x${source.codedHeight} remaining=${ready.size}")
    }

    private fun pollDuringReserve(run: Run) {
        if (run.observed || !run.watch || barrier != 0 || run.sent == 0) return
        val info = MediaCodec.BufferInfo()
        // At most one visible buffer replaces the one just removed from ready.
        repeat(4) {
            val index = delegate.dequeueOutputBufferIndex(info)
            if (index < 0) {
                if (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    barrier = index
                    run.watch = false
                    bursts.clear()
                }
                return
            }
            if (hidden.remove(info.presentationTimeUs)) delegate.releaseOutputBuffer(index,false)
            else {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) run.watch = false
                observeBurst(run, info)
                ready.addLast(Output(index,info))
                return
            }
        }
    }

    override fun dequeueOutputBufferIndex(bufferInfo:MediaCodec.BufferInfo):Int {
        val bridge=active
        sampleReserve(window.request)
        ready.pollFirst()?.let {
            val o=it.info
            bufferInfo.set(o.offset,o.size,o.presentationTimeUs,o.flags)
            if (bridge != null) pollDuringReserve(bridge)
            return rendererOutput(it.index, bufferInfo)
        }
        if(barrier!=0) return barrier.also { barrier=0 }
        while(true) {
            val index=delegate.dequeueOutputBufferIndex(bufferInfo)
            if(index<0)return index
            val time=bufferInfo.presentationTimeUs
            if(hidden.remove(time)) {
                delegate.releaseOutputBuffer(index,false)
                continue
            }
            return rendererOutput(index, bufferInfo)
        }
    }

    private fun rendererOutput(index: Int, info: MediaCodec.BufferInfo): Int {
        val bridge = active
        val time = info.presentationTimeUs
        if (bridge != null && time >= bridge.revealUs && info.size > 0 &&
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() == 0) {
            observeBurst(bridge, info)
            window.visible?.receipts?.decoded(time-bridge.shift)
            if (!bridge.first) {
                bridge.first=true
                bridge.request.record("DECODED","decodeUs=${(System.nanoTime()-bridge.startNs)/1000} " +
                    "firstDeltaUs=${time-bridge.revealUs} leadUs=${time-window.rendererUs}")
            }
            if(time>=bridge.endUs) {
                active=null
                hidden.clear()
            }
        }
        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() == 0)
            held.acquired(index, info.presentationTimeUs)
        else held.clear()
        return index
    }

    override fun releaseOutputBuffer(index: Int, render: Boolean) {
        held.released(index)
        delegate.releaseOutputBuffer(index, render)
    }

    override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
        held.released(index)
        delegate.releaseOutputBuffer(index, renderTimeStampNs)
    }

    private fun begin(request:CatchUpRequest,input:Int):Run? {
        val data=request.plan ?: return null
        if (request.savedUs!=0L || request.swapUs>=0) return null
        if (!window.advancing || window.offsetUs<0 || barrier!=0) {
            request.extraPackets = 0
            request.outcome = if (barrier != 0) "FORMAT_BARRIER" else "RENDERER_INACTIVE"
            return null
        }
        val shift=window.offsetUs
        val n=history.prefix(data,shift) ?: run {
            request.outcome="NO_CONTIGUOUS_PREFIX"
            return null
        }
        // Keep the short expansion through a reordered B-picture pair.
        // Recalculate it at every complete prefix, never at an open prefix.
        request.extraPackets = 0
        val base=data.startUs+shift
        val reveal=base+n*RecoveryPictures.STEP
        val lead=reveal-window.rendererUs
        val gain = request.cutUs + shift - reveal
        if (gain < RecoveryPictures.MIN_GAIN_US) {
            request.outcome = "NORMAL_CUT_NEAR"
            return null
        }
        val source = request.source
        if(checked!==request) {
            checked=request
            rate=runCatching {
                val caps=capabilities ?: return@runCatching 0.0
                val w=source.codedWidth
                val h=source.codedHeight
                val declared=caps.getSupportedFrameRatesFor(w,h).upper
                val achievable=caps.getAchievableFrameRatesFor(w,h)?.lower
                minOf(declared,achievable ?: minOf(120.0,declared/2.0))
            }.getOrDefault(0.0)
        }
        val boundedRate = bursts.bounded(source.codedWidth, source.codedHeight, System.nanoTime(), rate)
        val prefix=data.prefix(n)
        val need = RecoveryPictures.requiredReady(prefix.size, boundedRate)
        val target = if (need != null && lead >= need * RecoveryPictures.STEP)
            maxOf(RecoveryPictures.DEFAULT_READY, need) else RecoveryPictures.DEFAULT_READY
        sampleReserve(request, target)
        if (barrier!=0) {
            request.outcome="FORMAT_BARRIER"
            return null
        }
        if(ready.size<RecoveryPictures.MIN_FRAMES || ready.any { it.info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0 }){
            request.outcome="RESERVE_SHORT"
            return null
        }
        var pts=ready.first.info.presentationTimeUs
        if(pts<window.rendererUs || pts>=reveal) {
            request.outcome="RESERVE_POSITION"
            return null
        }
        for(o in ready) {
            if(o.info.presentationTimeUs!=pts || pts>=reveal) {
                request.outcome="RESERVE_GAP"
                return null
            }
            pts+=RecoveryPictures.STEP
        }
        // Never count compressed input as reserve. Only an unbroken dequeued
        // sequence covers the time spent submitting hidden reference pictures.
        val extra = held.extendsQueue(window.rendererUs, ready.first.info.presentationTimeUs)
        val decoded = ready.size + if (extra) 1 else 0
        request.maxReady = maxOf(request.maxReady, decoded)
        val cover=minOf(lead,decoded*RecoveryPictures.STEP)
        if(!RecoveryPictures.canFinish(cover,prefix.size,boundedRate)){
            request.extraPackets = RecoveryPictures.extraPackets(need, decoded, gain)
            if (!request.burstLogged) {
                request.burstLogged=true
                request.record("BURST_HEADROOM","retained=${prefix.size} coverUs=$cover rate=$boundedRate " +
                    "advertisedFps=$rate neededFrames=$need extraPackets=${request.extraPackets}")
            } else request.outcome="BURST_HEADROOM"
            return null
        }
        if ((delegate.getInputBuffer(input)?.capacity() ?: 0)<data.maxBytes) {
            request.outcome="ACCESS_UNIT_SIZE"
            return null
        }
        if(request.plan !== data || !request.commit(reveal-shift)) {
            request.outcome="FENCE_OR_PRESSURE"
            return null
        }
        val run=Run(request,data,base,prefix,n)
        window.visible=ArchiveCameraReadAhead.Recovered(request.source,reveal-shift,request.cutUs)
        request.savedUs=run.endUs-reveal
        request.maskCount=n-prefix.size
        request.record("COMMITTED","startUs=${data.startUs} pivot=$n retained=${prefix.size} " +
            "skipped=${request.maskCount} coverUs=$cover held=$extra rate=$boundedRate advertisedFps=$rate " +
            "neededFrames=$need earlierUs=${request.savedUs}")
        return run
    }

    override fun dequeueInputBufferIndex():Int {
        if(checked!==window.request)checked=null
        if(active==null && window.deferInput())return MediaCodec.INFO_TRY_AGAIN_LATER
        var index=delegate.dequeueInputBufferIndex()
        if(index<0)return index
        val request=window.request
        val run=active ?: request?.let { begin(it,index) }?.also { active=it } ?: return index
        while(run.sent<run.prefix.size) {
            val tick=run.prefix[run.sent++]
            val bytes=run.data.units[tick]
            // +1 us distinguishes every private input from the exact 20 ms
            // programme lattice. Even on older Android, these outputs cannot
            // be mistaken for visible frames or count towards a selection.
            val tag=run.base+run.data.order[tick]*RecoveryPictures.STEP+1L
            hidden.add(tag)
            val input=requireNotNull(delegate.getInputBuffer(index))
            input.clear()
            input.put(bytes)
            val flag=if(Build.VERSION.SDK_INT>=34) MediaCodec.BUFFER_FLAG_DECODE_ONLY else 0
            delegate.queueInputBuffer(index,0,bytes.size,tag,flag)
            index=delegate.dequeueInputBufferIndex()
            if(index<0)return index
        }
        return index
    }

    override fun queueInputBuffer(index:Int,offset:Int,size:Int,ptsUs:Long,flags:Int) {
        val run=active
        if(size>0 && flags and (MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM)==0) {
            history.add(ptsUs)
            if(run!=null && run.next<run.data.units.size && ptsUs in run.revealUs until run.endUs) {
                // One picture in, one out. The incumbent and new composition
                // use the same validated programme, sample clock and GOP.
                val i=run.next++
                val bytes=run.data.units[i]
                val time=run.base+run.data.order[i]*RecoveryPictures.STEP
                val input=requireNotNull(delegate.getInputBuffer(index))
                input.clear()
                input.put(bytes)
                delegate.queueInputBuffer(index,0,bytes.size,time,0)
                window.visible?.receipts?.submitted(time-run.shift)
                window.queued(time)
                return
            }
        }
        delegate.queueInputBuffer(index,offset,size,ptsUs,flags)
        if(size>0)window.queued(ptsUs)
    }

    override fun release() {
        try {
            while(ready.isNotEmpty()) delegate.releaseOutputBuffer(ready.removeFirst().index,false)
        } finally {
            window.reset()
            super.release()
        }
    }

    override fun flush() {
        ready.clear()
        held.clear()
        barrier=0
        hidden.clear()
        active=null
        checked=null
        history.clear()
        bursts.clear()
        window.reset()
        super.flush()
    }
}

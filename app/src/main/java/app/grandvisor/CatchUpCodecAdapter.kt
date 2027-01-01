package app.grandvisor

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.ForwardingMediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import java.util.ArrayDeque

/** A repeated notification can be buffered with its incumbent pictures.
 * Compare every key, including vendor keys. Unknown types and real changes
 * remain Media3 barriers. Never infer compatibility from dimensions alone. */
internal fun repeatedClearFormat(old: MediaFormat, next: MediaFormat, width: Int, height: Int): Boolean =
    runCatching {
        old.getString("mime") == "video/raw" &&
            old.getInteger("width") in 1..width && old.getInteger("height") in 1..height &&
            old.features.isEmpty() && next.features.isEmpty() &&
            old.keys == next.keys && old.keys.all { key ->
                val type = old.getValueTypeForKey(key)
                !key.startsWith("csd-") && type == next.getValueTypeForKey(key) && when (type) {
                    MediaFormat.TYPE_INTEGER -> old.getInteger(key) == next.getInteger(key)
                    MediaFormat.TYPE_LONG -> old.getLong(key) == next.getLong(key)
                    MediaFormat.TYPE_FLOAT -> old.getFloat(key).toRawBits() == next.getFloat(key).toRawBits()
                    MediaFormat.TYPE_STRING -> old.getString(key) == next.getString(key)
                    MediaFormat.TYPE_BYTE_BUFFER -> old.getByteBuffer(key) == next.getByteBuffer(key)
                    else -> false
                }
            }
    }.getOrDefault(false)

/** Scope is one clear, hardware HEVC renderer. Never touch an audio or secure input.
 * The normal IDR is already claimed in Media3. Bridge only its preceding GOP. */
@OptIn(UnstableApi::class)
internal class CatchUpCodecAdapter(
    private val delegate:MediaCodecAdapter,
    private val window: ArchiveCameraReadAhead,
    private val capabilities:MediaCodecInfo.VideoCapabilities?,
    private val adaptiveWidth: Int = 0,
    private val adaptiveHeight: Int = 0,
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
    private var rendererFormat: MediaFormat? = null
    private var stagedFormat: MediaFormat? = null
    private var beforeFormat = 0

    // A delegate may already be on a different format while the renderer
    // still owns the previous one. Publish each change at its output boundary.
    override fun getOutputFormat(): MediaFormat = rendererFormat ?: delegate.getOutputFormat()

    private fun control(index: Int): Int {
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) rendererFormat = delegate.getOutputFormat()
        return index
    }

    private fun stageRepeatedFormat(request: CatchUpRequest, next: MediaFormat): Boolean {
        val old = rendererFormat ?: return false
        if (ready.isEmpty() || stagedFormat != null ||
            !repeatedClearFormat(old, next, adaptiveWidth, adaptiveHeight)) return false
        stagedFormat = next
        beforeFormat = ready.size
        request.diagnostic("RESERVE_FORMAT_STAGED", "before=$beforeFormat")
        return true
    }

    // A codec-approved change of atlas dimensions can arrive with the private
    // IDR. Never skip its format event or let it precede an old picture. Only
    // accept the exact destination size in the configured adaptive envelope.
    private fun stageFormat(run: Run, next: MediaFormat): Boolean {
        if (run.decided || run.pending.isNotEmpty() || stagedFormat != null ||
            adaptiveWidth <= 0 || adaptiveHeight <= 0 || window.request !== run.request ||
            window.offsetUs != run.shift || !window.advancing) return false
        val old = rendererFormat ?: return false
        val source = run.request.source
        val compatible = runCatching {
            fun clearRaw(f: MediaFormat) =
                f.getString("mime") == "video/raw" &&
                f.getInteger("width") in 1..adaptiveWidth && f.getInteger("height") in 1..adaptiveHeight &&
                f.getInteger("rotation-degrees", 0) == 0 &&
                f.getInteger("sar-width", 1) == 1 && f.getInteger("sar-height", 1) == 1 &&
                !f.keys.any { it.startsWith("csd-") } &&
                !listOf("secure-playback", "tunneled-playback").any {
                    f.containsFeature(it) && f.getFeatureEnabled(it)
                }
            clearRaw(old) && clearRaw(next) &&
                next.getInteger("width") == source.codedWidth && next.getInteger("height") == source.codedHeight &&
                next.getInteger("crop-left", 0) == 0 && next.getInteger("crop-top", 0) == 0 &&
                next.getInteger("crop-right", source.codedWidth - 1) == source.codedWidth - 1 &&
                next.getInteger("crop-bottom", source.codedHeight - 1) == source.codedHeight - 1 &&
                listOf("color-format", "color-range", "color-standard", "color-transfer").all {
                    old.getInteger(it) == next.getInteger(it)
                } && listOf("profile", "level", "bit-depth", "android._dataspace").all {
                    old.getInteger(it, -1) == next.getInteger(it, -1)
                } && listOf("hdr-static-info", "hdr10-plus-info").all {
                    old.getByteBuffer(it) == next.getByteBuffer(it)
                }
        }.getOrDefault(false)
        if (!compatible) return false
        beforeFormat = ready.size
        stagedFormat = next
        run.request.record("QUEUE_FORMAT_STAGED", "coded=${source.codedWidth}x${source.codedHeight} before=$beforeFormat")
        return true
    }

    private class Run(val request:CatchUpRequest,val data:RecoveryPictures,
                      val base:Long,val prefix:List<Int>,var next:Int,firstTick:Int) {
        var sent=0
        val shift=base-data.startUs
        val startNs=System.nanoTime()
        val boundaryUs=base+next*RecoveryPictures.STEP
        val earliestUs=base+firstTick*RecoveryPictures.STEP
        var revealUs=boundaryUs
        var lastIncumbentUs=Long.MIN_VALUE
        val replacements=HashSet<Long>()
        val pending=ArrayDeque<Output>()
        var decided=earliestUs==boundaryUs
        val endUs=base+RecoveryPictures.GROUP_US
        var first=false
        var observed=false
        var watch=true
    }

    // Poll immediately available output only. Media3 may still own the last
    // dequeued frame when it asks for more input. Count newly available frames
    // then too, always preserving output order and format/EOS barriers.
    private fun sampleReserve(request:CatchUpRequest?, limit:Int = RecoveryPictures.DEFAULT_READY) {
        if (request!=null && (request.plan!=null || request.stagingReserve()) &&
            active==null && request.savedUs==0L && barrier==0 &&
            (ready.peekLast()?.info?.flags ?: 0) and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0 &&
            window.advancing && window.offsetUs>=0 && request.swapUs<0 &&
            window.rendererUs-window.offsetUs < request.cutUs-RecoveryPictures.MIN_GAIN_US) {
            while (ready.size<limit) {
                val info=MediaCodec.BufferInfo()
                val index=delegate.dequeueOutputBufferIndex(info)
                if(index<0) {
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    // One control boundary at most. Older pictures leave first,
                    // then the notification, then the newly sampled pictures.
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED &&
                        stageRepeatedFormat(request, delegate.getOutputFormat())) continue
                    barrier = index
                    request.diagnostic("RESERVE_CONTROL", "code=$index ready=${ready.size} staged=${stagedFormat!=null}")
                    break
                }
                ready.addLast(Output(index,info))
                if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0)break
            }
            request.maxReady=maxOf(request.maxReady,ready.size)
            if(ready.size<RecoveryPictures.MIN_FRAMES) request.blocked("RESERVE_SHORT")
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

    private fun abandonOverlap(run: Run, reason: String) {
        if (run.decided) return
        run.decided = true
        while (run.pending.isNotEmpty()) delegate.releaseOutputBuffer(run.pending.removeFirst().index, false)
        run.request.record("QUEUE_RETAINED", "reason=$reason boundaryUs=${run.boundaryUs-run.shift}")
    }

    /**
     * Private inputs carry a +2 us tag. They never go directly to Media3.
     * Keep the incumbent until a complete, matching suffix exists. Shorten
     * the suffix if its first slots have already gone to the renderer.
     */
    private fun privateOutput(run: Run, index: Int, info: MediaCodec.BufferInfo): Boolean {
        val tag = info.presentationTimeUs
        if (hidden.remove(tag)) {
            delegate.releaseOutputBuffer(index, false)
            return true
        }
        if (!run.replacements.remove(tag)) {
            // A vendor can round a private timestamp back onto an old tick
            // or deliver a tag twice. Permit only as-yet unseen incumbent
            // frames on this closed prefix. Never discard control buffers.
            if (tag in run.base until run.boundaryUs && info.size > 0 &&
                info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() == 0) {
                if (tag <= run.lastIncumbentUs || (tag - run.base) % RecoveryPictures.STEP != 0L) {
                    delegate.releaseOutputBuffer(index, false)
                    abandonOverlap(run, "PRIVATE_TIMESTAMP")
                    return true
                }
                run.lastIncumbentUs = tag
            }
            return false
        }
        val time = tag - RecoveryReceipts.REPLACEMENT_TAG
        if (run.decided || !window.advancing || window.offsetUs != run.shift ||
            window.request !== run.request || info.size <= 0 ||
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() != 0) {
            delegate.releaseOutputBuffer(index, false)
            abandonOverlap(run, "OWNER_OR_OUTPUT")
            return true
        }
        val next = time + RecoveryPictures.STEP
        if (ready.isEmpty() || time < ready.first.info.presentationTimeUs || time < window.rendererUs) {
            delegate.releaseOutputBuffer(index, false)
            if (next == run.boundaryUs) abandonOverlap(run, "LATE")
            return true
        }
        if (run.pending.isNotEmpty() && run.pending.last.info.presentationTimeUs + RecoveryPictures.STEP != time) {
            delegate.releaseOutputBuffer(index, false)
            abandonOverlap(run, "ORDER")
            return true
        }
        info.presentationTimeUs = time
        run.pending.addLast(Output(index, info))
        if (next != run.boundaryUs) return true
        // Validate the whole tail before releasing even one old buffer.
        val incoming = run.pending.descendingIterator()
        val old = ready.descendingIterator()
        while (incoming.hasNext()) {
            if (!old.hasNext() || old.next().info.presentationTimeUs != incoming.next().info.presentationTimeUs) {
                abandonOverlap(run, "NO_MATCH")
                return true
            }
        }
        val count = run.pending.size
        if (stagedFormat != null) {
            // All matched incumbents must precede this event. No replacement
            // may straddle two output formats.
            if (beforeFormat != ready.size) {
                abandonOverlap(run, "FORMAT_ORDER")
                return true
            }
            beforeFormat -= count
        }
        run.revealUs = run.pending.first.info.presentationTimeUs
        repeat(count) { delegate.releaseOutputBuffer(ready.removeLast().index, false) }
        ready.addAll(run.pending)
        run.pending.clear()
        run.decided = true
        run.request.savedUs = run.endUs - run.revealUs
        run.request.record("QUEUE_REPLACED", "pictures=$count advancedUs=${run.boundaryUs-run.revealUs}")
        return true
    }

    private fun pollDuringReserve(run: Run) {
        if (run.observed || !run.watch || barrier != 0 || run.sent == 0) return
        if (run.decided && stagedFormat != null) return
        // Nonblocking. A bounded number of private outputs plus at most
        // one public buffer, with no sleeps or extra input requests.
        repeat(if (run.decided) 4 else RecoveryPictures.EXTENDED_OVERLAP + 2) {
            val info = MediaCodec.BufferInfo()
            val index = delegate.dequeueOutputBufferIndex(info)
            if (index < 0) {
                if (index != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val next = delegate.getOutputFormat()
                        if (stageRepeatedFormat(run.request, next) || stageFormat(run, next)) {
                            bursts.clear()
                            return@repeat
                        }
                    }
                    abandonOverlap(run, "FORMAT")
                    barrier = index
                    run.watch = false
                    bursts.clear()
                }
                return
            }
            if (!privateOutput(run, index, info)) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) run.watch = false
                if (!run.watch || stagedFormat != null || info.presentationTimeUs >= run.boundaryUs)
                    abandonOverlap(run, "BOUNDARY")
                observeBurst(run, info)
                ready.addLast(Output(index,info))
                return
            }
        }
    }

    override fun dequeueOutputBufferIndex(bufferInfo:MediaCodec.BufferInfo):Int {
        val bridge=active
        sampleReserve(window.request)
        // Poll before handing an incumbent slot away. A late replacement
        // cannot touch an output owned by Media3, including its held picture.
        val polling = bridge != null && !bridge.decided && ready.isNotEmpty()
        if (bridge != null && polling) pollDuringReserve(bridge)
        // beforeFormat shrinks with each returned or replaced incumbent.
        // A failed/late attempt still delivers the actual format after the
        // final old output, before any new packet or second control event.
        if (stagedFormat != null && beforeFormat == 0) {
            rendererFormat = stagedFormat
            stagedFormat = null
            return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
        }
        ready.pollFirst()?.let {
            if (stagedFormat != null) beforeFormat--
            val o=it.info
            bufferInfo.set(o.offset,o.size,o.presentationTimeUs,o.flags)
            if (bridge != null) {
                if (!polling) pollDuringReserve(bridge)
                while (bridge.pending.isNotEmpty() &&
                    bridge.pending.first.info.presentationTimeUs <= o.presentationTimeUs)
                    delegate.releaseOutputBuffer(bridge.pending.removeFirst().index, false)
                if (ready.isEmpty()) abandonOverlap(bridge, "DRAINED")
            }
            return rendererOutput(it.index, bufferInfo)
        }
        if(barrier!=0) return control(barrier.also { barrier=0 })
        while(true) {
            val index=delegate.dequeueOutputBufferIndex(bufferInfo)
            if(index<0)return control(index)
            if (bridge != null && privateOutput(bridge,index,bufferInfo)) continue
            return rendererOutput(index, bufferInfo)
        }
    }

    private fun rendererOutput(index: Int, info: MediaCodec.BufferInfo): Int {
        val bridge = active
        val time = info.presentationTimeUs
        if (bridge != null && time >= bridge.revealUs && info.size > 0 &&
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv() == 0) {
            observeBurst(bridge, info)
            window.visible?.receipts?.decoded(time-bridge.shift, replaced=time < bridge.boundaryUs)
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
            request.blocked(if (barrier != 0) "FORMAT_BARRIER" else "RENDERER_INACTIVE")
            return null
        }
        val shift=window.offsetUs
        val n=history.prefix(data,shift) ?: run {
            request.blocked("NO_CONTIGUOUS_PREFIX")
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
            request.blocked("NORMAL_CUT_NEAR")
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
        val target = RecoveryPictures.reserveTarget(lead,need)
        sampleReserve(request, target)
        if (barrier!=0) {
            request.blocked("FORMAT_BARRIER")
            return null
        }
        if(ready.size<RecoveryPictures.MIN_FRAMES || ready.any {
                it.info.size <= 0 || it.info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME.inv()!=0 }){
            request.blocked("RESERVE_SHORT")
            return null
        }
        var pts=ready.first.info.presentationTimeUs
        if(pts<window.rendererUs || pts>=reveal) {
            request.blocked("RESERVE_POSITION")
            return null
        }
        for(o in ready) {
            if(o.info.presentationTimeUs!=pts || pts>=reveal) {
                request.blocked("RESERVE_GAP")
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
            request.extraPackets = data.burstExtension(n, prefix.size, decoded, gain, boundedRate)
            if (!request.burstLogged) {
                request.burstLogged=true
                request.record("BURST_HEADROOM","pivot=$n retained=${prefix.size} coverUs=$cover rate=$boundedRate gainUs=$gain " +
                    "advertisedFps=$rate neededFrames=$need extraPackets=${request.extraPackets}")
            } else request.blocked("BURST_HEADROOM")
            return null
        }
        if ((delegate.getInputBuffer(input)?.capacity() ?: 0)<data.maxBytes) {
            request.blocked("ACCESS_UNIT_SIZE")
            return null
        }
        val ownedTail = reveal - ready.last.info.presentationTimeUs
        // Recover from the prefix without replacing any incumbent across
        // an unpublished control event. The renderer still sees that event.
        val schedule = data.schedule(n, prefix, lead, cover, if (stagedFormat == null) ownedTail else 0L, boundedRate)
        val earliest = base + schedule.first * RecoveryPictures.STEP
        if(request.plan !== data || !request.commit(earliest-shift)) {
            request.blocked("FENCE_OR_PRESSURE")
            return null
        }
        val run=Run(request,data,base,schedule.packets,n,schedule.first)
        run.lastIncumbentUs = ready.last.info.presentationTimeUs
        window.visible=ArchiveCameraReadAhead.Recovered(request.source,earliest-shift,request.cutUs)
        request.savedUs=run.endUs-reveal
        request.maskCount=n-run.prefix.size
        if (DiagnosticLogs.recording) request.diagnostic("QUEUE_PLAN",
            "decision=${schedule.queue} overlap=${n-schedule.first} leadUs=$lead coverUs=$cover " +
                "ownedTailUs=$ownedTail ready=${ready.size} held=$extra reserveTarget=$target " +
                "tailTooFar=${ownedTail>=RecoveryPictures.overlapLimit(lead,cover)*RecoveryPictures.STEP} " +
                "normalPackets=${prefix.size} selectedPackets=${schedule.packets.size} rate=$boundedRate")
        request.record("COMMITTED","startUs=${data.startUs} pivot=$n retained=${run.prefix.size} queued=${n-schedule.first} " +
            "skipped=${request.maskCount} coverUs=$cover held=$extra rate=$boundedRate advertisedFps=$rate " +
            "neededFrames=$need earlierUs=${request.savedUs} stagedPackets=${request.stagedPackets}")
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
            val time=run.base+run.data.order[tick]*RecoveryPictures.STEP
            val overlap = time >= run.earliestUs
            val tag = time + if (overlap) RecoveryReceipts.REPLACEMENT_TAG else 1L
            if (overlap) {
                run.replacements.add(tag)
                window.visible?.receipts?.submitted(time-run.shift)
            } else hidden.add(tag)
            val input=requireNotNull(delegate.getInputBuffer(index))
            input.clear()
            input.put(bytes)
            val flag=if(!overlap && Build.VERSION.SDK_INT>=34) MediaCodec.BUFFER_FLAG_DECODE_ONLY else 0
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
            if(run!=null && run.next<run.data.units.size && ptsUs in run.boundaryUs until run.endUs) {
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
            active?.let { abandonOverlap(it, "RELEASE") }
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
        beforeFormat=0
        stagedFormat=null
        rendererFormat=null
        hidden.clear()
        active=null
        checked=null
        history.clear()
        bursts.clear()
        window.reset()
        super.flush()
    }
}

package app.grandvisor.tiled

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Future

/** Deterministic local CMAF units backed by the canonical native parent.
 * The descriptor consists only of Rust-generated headers and extents.
 * All range retries use precisely this same byte representation. */
internal class ProgressiveCmafView(
    private val parentSize:Int,descriptor:ByteArray,
    private val readParent:(ByteArray,Int,Int,Int)->Unit,
    private val releaseParent:()->Unit
):AutoCloseable{
    private data class UnitExtent(val start:Int,val header:ByteArray,val payloadStart:Int,val payloadSize:Int){
        val end:Int get()=start+header.size+payloadSize
    }
    private val released=java.util.concurrent.atomic.AtomicBoolean(false)
    private val units:List<UnitExtent>
    val size:Int
    init{
        require(descriptor.size>=16)
        val input=ByteBuffer.wrap(descriptor).order(ByteOrder.BIG_ENDIAN)
        val count=input.int
        var payload=input.int
        require(count in 1..513 && payload in 116..parentSize)
        var stream=0
        units=List(count){index->
            require(input.remaining()>=8)
            val h=input.int;val n=input.int
            require(h in 116..228 && (h-100)%16==0 && (index!=0 || h==116))
            require(n>0 && n<=parentSize-payload && input.remaining()>=h)
            val header=ByteArray(h).also{input.get(it)}
            UnitExtent(stream,header,payload,n).also{
                stream=Math.addExact(Math.addExact(stream,h),n);payload=Math.addExact(payload,n)
            }
        }
        require(!input.hasRemaining() && payload==parentSize)
        size=stream
    }
    fun readInto(target:ByteArray,offset:Int,start:Int,count:Int){
        check(!released.get())
        require(start>=0 && count>=0 && start<=size-count && offset>=0 && offset<=target.size-count)
        if(count==0)return
        var cursor=start;var dest=offset;var left=count
        var index=0;var high=units.lastIndex
        while(index<high){
            val mid=(index+high) ushr 1
            if(cursor>=units[mid].end)index=mid+1 else high=mid
        }
        while(left>0){
            val unit=units[index]
            val relative=cursor-unit.start
            val n=if(relative<unit.header.size){
                minOf(left,unit.header.size-relative).also{unit.header.copyInto(target,dest,relative,relative+it)}
            }else{
                val at=relative-unit.header.size
                minOf(left,unit.payloadSize-at).also{readParent(target,dest,unit.payloadStart+at,it)}
            }
            cursor+=n;dest+=n;left-=n
            if(cursor==unit.end)index++
        }
    }
    fun matches(ordinal:Int,expectedSize:Int,digest:ByteArray):Boolean{
        val unit=units.getOrNull(ordinal)?:return false
        if(unit.end-unit.start!=expectedSize)return false
        return hashCmafBytes(expectedSize){bytes,offset,count->readInto(bytes,0,unit.start+offset,count)}.contentEquals(digest)
    }
    override fun close(){
        if(released.compareAndSet(false,true)){
            units.forEach{it.header.fill(0)}
            releaseParent()
        }
    }
}

private fun hashCmafBytes(size:Int,read:(ByteArray,Int,Int)->Unit):ByteArray{
    val digest=MessageDigest.getInstance("SHA-256")
    val scratch=ByteArray(minOf(size,32768))
    try{
        var at=0
        while(at<size){
            val count=minOf(scratch.size,size-at)
            read(scratch,at,count);digest.update(scratch,0,count);at+=count
        }
        return digest.digest()
    }finally{scratch.fill(0)}
}
private fun digestLease(lease:FragmentReadLease):ByteArray=
    if(lease is NativeFragmentLease) lease.sha256Bytes()
    else hashCmafBytes(lease.size){bytes,offset,count->lease.readTo(bytes,0,offset,count)}

internal data class ProgressiveUnitProof(val size:Int,val digest:ByteArray)

/** Bounded, generation-specific retry evidence. Never resume an early byte
 * range against a different parent; do not evict evidence to make room. */
internal class ProgressiveRetryLedger {
    private val entries=LinkedHashMap<Pair<Int,Long>,List<ProgressiveUnitProof>>()
    @Synchronized fun store(number:Int,epoch:Long,proofs:List<ProgressiveUnitProof>):Boolean {
        val key=number to epoch
        if(proofs.isEmpty() || proofs.size>513 || (key !in entries && entries.size>=4))return false
        entries.remove(key)?.forEach{it.digest.fill(0)}
        entries[key]=proofs.map{ProgressiveUnitProof(it.size,it.digest.copyOf())}
        return true
    }
    @Synchronized fun take(number:Int,epoch:Long)=entries.remove(number to epoch).orEmpty()
    @Synchronized fun clear(){
        entries.values.flatten().forEach{it.digest.fill(0)}
        entries.clear()
    }
}

/** A single producer and local Media3 reader. Consumed native units retire
 * immediately. Only a fixed-size digest per admitted unit survives to prove
 * the complete parent's prefix; no whole composed payload sits on the JVM.
 * No network worker waits on an unavailable queue slot. */
internal class ProgressiveCmafLocalRead(
    val number:Int,val epoch:Long,private val position:Long,private val length:Long,
    private val current:()->Boolean,private val poison:()->Unit,
    private val firstEarlyRead:()->Unit={},
    private val retryProofs:List<ProgressiveUnitProof> = emptyList(),
    private val saveRetry:((List<ProgressiveUnitProof>)->Boolean)?=null
):AutoCloseable{
    // Opaque identity only. A retry owns another token even if the number,
    // epoch and prefix digest happen to match the previous resource.
    internal val readIdentity = Any()
    private var delivery: app.grandvisor.A12ProgressiveDelivery? = null
    internal val deliveryToken get() = delivery?.reader
    @Volatile private var firstUnitCopied = false

    // Bound before dispatching the producer. A retry gets a fresh receipt.
    fun bindDelivery(intent: Long, atlas: Long) {
        delivery = app.grandvisor.A12Trace.bindReader(intent, atlas, number, epoch)
    }
    fun parentReceived(at: Long) { delivery?.received(at) }

    // Called only after the second Media3 owner check. A successful read
    // of just the moof or a partial IDR cannot count as consumption.
    fun ownerConsumed() {
        if (firstUnitCopied) {
            firstUnitCopied = false
            delivery?.consumed()
        }
    }
    private data class Pending(val start:Int,val lease:FragmentReadLease)
    private val lock=java.lang.Object()
    private val proofs=ArrayList<ProgressiveUnitProof>().apply{addAll(retryProofs)}
    val recovering=retryProofs.isNotEmpty()
    private val pending=ArrayDeque<Pending>()
    private var queuedBytes=0
    private var publishedBytes=0
    private var complete:ProgressiveCmafView?=null
    private var failure:IOException?=null
    private var closed=false
    private var task:Future<*>?=null
    private var cursor=position
    private var remaining=length
    private data class TailEstimate(val remainingMs: Long, val observedMs: Long)
    private var tailEstimate: TailEstimate? = null
    @Volatile var ready=false
        private set
    init{require(position>=0L && (length>=0L || length==-1L))}
    internal enum class PreparedTransfer { QUEUED_NATIVE_UNIT, VALIDATED_PARENT }

    fun observeTail(remainingMs: Long?, observedMs: Long) = synchronized(lock) {
        tailEstimate = remainingMs?.let { TailEstimate(it, observedMs) }
        lock.notifyAll()
    }

    private fun queuedTailFits(timeToCutMs: Long, frameRate: Double, nowMs: Long): Boolean {
        if (pending.size < 2 || !frameRate.isFinite() || frameRate <= 0.0) return false
        val estimate = tailEstimate ?: return false
        val age = nowMs - estimate.observedMs
        if (age !in 0L..ArchiveCameraChange.QUEUE_LEAD_MS) return false
        if (estimate.remainingMs == 0L) return true
        val pictures = 1 + (pending.size - 1) * 8
        val bufferedMs = (pictures * 1000.0 / frameRate).toLong()
        return estimate.remainingMs + age <= timeToCutMs + bufferedMs - ArchiveCameraChange.QUEUE_LEAD_MS
    }

    fun tailFits(timeToCutMs: Long, frameRate: Double, nowMs: Long): Boolean = synchronized(lock) {
        !closed && failure == null && current() &&
            (complete != null || queuedTailFits(timeToCutMs, frameRate, nowMs))
    }

    /** Keep the same producer when its first units beat its tail estimate.
     * The enclosing probe owns cancellation and the original time budget.
     * A consumed boundary can still fall back to the same indexed parent. */
    fun awaitMovingPrefix(frameRate: Double, nowMs: () -> Long, runwayMs: () -> Long?): Boolean =
        synchronized(lock) {
            while (true) {
                checkCurrent()
                if (complete != null) return@synchronized false
                val runway = runwayMs()
                if (runway != null && queuedTailFits(runway, frameRate, nowMs())) return@synchronized true
                await()
            }
            @Suppress("UNREACHABLE_CODE") false
        }

    /** Snapshot the resource available at handoff. A queued unit does not
     * establish that Media3 read it before the network finished. */
    fun preparedTransfer(minimumUnits: Int = 1): PreparedTransfer? = synchronized(lock) {
        require(minimumUnits > 0)
        if (closed || failure != null || !current()) return@synchronized null
        when {
            complete != null -> PreparedTransfer.VALIDATED_PARENT
            pending.size >= minimumUnits -> PreparedTransfer.QUEUED_NATIVE_UNIT
            else -> null
        }
    }

    fun attach(future:Future<*>)=synchronized(lock){
        if(closed)future.cancel(true)else task=future
    }
    private fun accepts()=!closed && current() && failure==null && complete==null &&
        !recovering && position==0L && length==-1L && proofs.size<513
    fun canOffer():Boolean=synchronized(lock){
        accepts() && pending.size<32 && queuedBytes<=2*1024*1024
    }
    /** Caller owns the lease until true is returned. The optional cold
     * initializer runs before the first unit becomes observable to open/read. */
    private val producer = Any()
    fun offer(ordinal:Int,unit:FragmentReadLease,beforeFirst:()->Boolean={true}):Boolean {
        // Serialize producers, never Media3, while hashing the caller's lease.
        synchronized(producer) {
            fun eligible()=accepts() && ordinal==proofs.size && unit.size in 117..2*1024*1024 &&
                pending.size<32 && unit.size<=4*1024*1024-queuedBytes
            synchronized(lock) { if (!eligible()) return false }
            val proof=ProgressiveUnitProof(unit.size,digestLease(unit))
            var adopted=false
            try {
                synchronized(lock) {
                    if (!eligible() || ordinal==0 && (!beforeFirst() || !eligible())) return false
                    pending.addLast(Pending(publishedBytes,unit))
                    proofs.add(proof)
                    queuedBytes=Math.addExact(queuedBytes,unit.size)
                    publishedBytes=Math.addExact(publishedBytes,unit.size)
                    adopted=true
                    delivery?.offered(unit.size)
                    ready=true
                    lock.notifyAll()
                    return true
                }
            } finally {
                if (!adopted) proof.digest.fill(0)
            }
        }
    }
    private fun retirePending(){
        while(pending.isNotEmpty())pending.removeFirst().lease.close()
        queuedBytes=0
    }
    private fun clearProofs(){proofs.forEach{it.digest.fill(0)};proofs.clear()}
    fun finish(view:ProgressiveCmafView):Boolean {
        synchronized(producer) {
            // A concurrent close/fail can wipe the live ledger during the
            // comparison. Snapshot only the bounded digests, never the body.
            fun open()=!closed && current() && failure==null && complete==null
            val snapshot=synchronized(lock) {
                if (!open()) null else proofs.map { it.copy(digest=it.digest.copyOf()) }
            }
            if (snapshot==null) { view.close(); return false }
            var installed=false
            try {
                try {
                    if(snapshot.withIndex().any{(ordinal,proof)->!view.matches(ordinal,proof.size,proof.digest)})
                        throw ArchiveVodMediaException("Completed Rust parent disagrees with independently delivered units",false)
                } catch(error:Exception) {
                    synchronized(lock) { if (open()) failLocked(error) }
                    return false
                }
                synchronized(lock) {
                    if (!open() || snapshot.size!=proofs.size) return false
                    complete=view
                    installed=true
                    delivery?.verified()
                    try{retirePending()}finally{clearProofs();ready=true;lock.notifyAll()}
                    return true
                }
            } finally {
                snapshot.forEach { it.digest.fill(0) }
                if (!installed) view.close()
            }
        }
    }
    private fun failLocked(error:Throwable){
        if(closed || failure!=null)return
        ready=false
        delivery?.failed()
        val hasEvidence=publishedBytes>0 || recovering
        val transient=error is IOException && (error !is ArchiveVodMediaException || error.retryable)
        failure=if(hasEvidence){
            val saved=transient && current() && saveRetry?.invoke(proofs)==true
            if(!saved)poison()
            ArchiveVodMediaException("Progressive parent failed after early publication",saved,error)
        }else if(error is IOException)error else IOException("Progressive parent failed",error)
        try{retirePending()}finally{clearProofs();lock.notifyAll()}
    }
    fun fail(error:Throwable)=synchronized(lock){failLocked(error)}
    private fun checkCurrent(){
        if(closed || !current() || Thread.currentThread().isInterrupted)
            throw InterruptedIOException("Progressive generation cancelled")
        failure?.let{throw it}
    }
    private fun await(){
        try{lock.wait(100L)}catch(e:InterruptedException){
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Progressive read interrupted").apply{initCause(e)}
        }
    }
    fun openLength(minimumUnits: Int = 1): Long = synchronized(lock) {
        require(minimumUnits > 0)
        while(true){
            checkCurrent()
            val view=complete
            if(view!=null){
                if(position>view.size)throw IOException("Progressive range outside resource")
                return@synchronized minOf(view.size.toLong()-position,if(length<0)Long.MAX_VALUE else length)
            }
            if (publishedBytes > 0 && proofs.size >= minimumUnits) return@synchronized -1L
            await()
        }
        @Suppress("UNREACHABLE_CODE") -1L
    }
    fun read(target:ByteArray,offset:Int,count:Int):Int=synchronized(lock){
        require(offset>=0 && count>=0 && offset<=target.size-count)
        if(count==0)return@synchronized 0
        while(true){
            checkCurrent()
            if(remaining==0L)return@synchronized -1
            val view=complete
            if(view!=null){
                if(cursor>=view.size)return@synchronized -1
                val n=minOf(count.toLong(),view.size-cursor,if(remaining<0)Long.MAX_VALUE else remaining).toInt()
                view.readInto(target,offset,cursor.toInt(),n)
                cursor+=n;if(remaining>=0)remaining-=n
                return@synchronized n
            }
            val unit=pending.peekFirst()
            if(unit!=null){
                val relative=Math.toIntExact(cursor-unit.start)
                check(relative in 0 until unit.lease.size)
                val n=minOf(count,unit.lease.size-relative)
                unit.lease.readTo(target,offset,relative,n)
                if(cursor==0L)firstEarlyRead()
                cursor+=n
                if(relative+n==unit.lease.size){
                    pending.removeFirst();queuedBytes-=unit.lease.size;unit.lease.close()
                    if (unit.start == 0 && delivery != null) firstUnitCopied = true
                }
                return@synchronized n
            }
            await()
        }
        @Suppress("UNREACHABLE_CODE") -1
    }
    override fun close(){
        val future=synchronized(lock){
            if(closed)return
            if(failure==null && complete==null && (recovering || (publishedBytes>0 && cursor>position)) && current()){
                if(saveRetry?.invoke(proofs)!=true)poison()
            }
            closed=true;ready=false
            delivery?.closed()
            val view=complete;complete=null
            val running=task;task=null
            try{retirePending()}finally{
                clearProofs()
                try{view?.close()}finally{lock.notifyAll();running?.cancel(true)}
            }
            running
        }
        future?.cancel(true)
    }
}

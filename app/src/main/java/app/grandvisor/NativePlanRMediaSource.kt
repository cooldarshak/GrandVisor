package app.grandvisor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.security.KeyStore

/** Returned only for pre-request native admission rejection. */
internal class NativeMediaAdmissionException(val code:Long):IOException(
    if(code == -4L) "Native media session capacity reached" else "Native media client missing or protocol mismatch")

/** Local native invariant/runtime failure is not an outage or a retryable request failure. */
internal class NativeMediaRuntimeException(val code:Long):IOException("Native media runtime failure")
internal class NativeMediaRejectedException:IOException("Native media response rejected")
internal class NativeMediaTransportIOException:IOException("Confirmed native transport I/O failure")
internal class NativeMediaUnknownIOException:IOException("Unclassified native request I/O failure")

/** Explicit diagnostic alternative; root set is the Android system CA store.
 * No user CA, trust bypass, external proxy bypass, licence or API requests. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NativePlanRMediaSource(
    private val mode:Int,private val userAgent:String,private val defaults:Map<String,String>,
    private val onFailure:(String)->Unit={},
    private val onNativeOpenTiming: ((Long,Long)->Unit)? = null,
    private val nativeSpans: NativeRequestSpans? = null,
    private val onProtocol:(String)->Unit
):BaseDataSource(true),PlanRHttpStatus {
    companion object{
        @Volatile private var prepared=0
        @Synchronized fun prepare(mode:Int):Boolean{
            // Reconfirm the native client even when Java remembers this mode.
            // Native prepare deduplicates the exact root hash and mode itself.
            val ok=try{
                val ks=KeyStore.getInstance("AndroidCAStore").apply{load(null)}
                val roots=ks.aliases().toList().filter{it.startsWith("system:")}
                    .mapNotNull{ks.getCertificate(it)?.encoded}
                require(roots.isNotEmpty()&&roots.size<=512&&roots.sumOf{it.size.toLong()+4}<=1024*1024-4)
                val bytes=ByteArrayOutputStream()
                DataOutputStream(bytes).use{out->
                    out.writeInt(roots.size)
                    roots.forEach{out.writeInt(it.size);out.write(it)}
                }
                val packet=bytes.toByteArray()
                try{NativePlanRHttp.prepare(mode,packet)}finally{packet.fill(0)}
            }catch(_:Exception){false}catch(_:LinkageError){false}
            if(ok)prepared=mode
            else{prepared=0;runCatching{NativePlanRHttp.retire()}}
            return ok
        }
        @Synchronized fun retire(){
            if(prepared==0)return
            prepared=0
            runCatching{NativePlanRHttp.retire()}
        }
        fun eligible(spec:DataSpec,mode:Int):Boolean{
            if(prepared!=mode||spec.uri.scheme!="https"||spec.uri.userInfo!=null||
                spec.httpBody!=null||spec.httpMethod !in listOf(DataSpec.HTTP_METHOD_GET,DataSpec.HTTP_METHOD_HEAD))return false
            // Do not route around configured Android proxy policy.
            return runCatching{
                ProxySelector.getDefault()?.select(URI(spec.uri.toString()))?.all{it.type()==Proxy.Type.DIRECT}!=false
            }.getOrDefault(false)
        }
    }
    private var handle=0L
    private var opened=false
    private var code=-1
    private var currentUri:Uri?=null
    private var headers:Map<String,List<String>> = emptyMap()
    override fun planRResponseCode()=code
    override fun getUri()=currentUri
    override fun getResponseHeaders()=headers
    private fun checkInterrupted(){
        if(Thread.currentThread().isInterrupted)throw InterruptedIOException("Native media request cancelled")
    }
    private fun failure(code:Long):IOException{
        onFailure(when(code){-2L->"TIMEOUT";-3L->"IO_UNKNOWN";-4L->"SESSION_CAPACITY";-7L->"CLIENT_OR_PROTOCOL_MISMATCH";-6L->"CANCELLED";-8L->"RUNTIME_PANIC";-9L->"RUNTIME_FAILURE";-10L->"CONFIRMED_TRANSPORT_IO";else->"RESPONSE_REJECTED"})
        return when(code){
            -2L->SocketTimeoutException("Native media timeout")
            -3L->NativeMediaUnknownIOException()
            -10L->NativeMediaTransportIOException()
            -4L,-7L->NativeMediaAdmissionException(code)
            -6L->InterruptedIOException("Native media request cancelled")
            -8L,-9L->NativeMediaRuntimeException(code)
            else->NativeMediaRejectedException()
        }
    }
    private fun packet(spec:DataSpec):ByteArray{
        val all=linkedMapOf<String,String>()
        fun put(name:String,value:String){all[name.lowercase(java.util.Locale.ROOT)]=value}
        defaults.forEach(::put);put("User-Agent",userAgent);spec.httpRequestHeaders.forEach(::put)
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use{out->
            fun field(value:String){val b=value.toByteArray(Charsets.UTF_8);require(b.size<=32768);out.writeInt(b.size);out.write(b);b.fill(0)}
            field(spec.uri.toString());out.writeInt(all.size)
            all.forEach{(k,v)->field(k);field(v)}
        }
        return bytes.toByteArray()
    }
    override fun open(dataSpec:DataSpec):Long{
        check(handle==0L)
        checkInterrupted()
        transferInitializing(dataSpec)
        val request=packet(dataSpec)
        val head=dataSpec.httpMethod==DataSpec.HTTP_METHOD_HEAD
        val speculative=MediaRequestRole.current()==PlanVRequestRole.SPECULATIVE
        val result=try{
            if(nativeSpans==null) NativePlanRHttp.openWithRole(mode,request,head,dataSpec.position,dataSpec.length,speculative)
            else NativePlanRHttp.openTimed(mode,request,head,dataSpec.position,dataSpec.length,speculative,nativeSpans.words)
        }finally{request.fill(0)}
        if(result<=0L)nativeSpans?.openError=result
        if(result<=0L)throw failure(result)
        handle=result
        try{
            checkInterrupted()
            val metadata=NativePlanRHttp.metadata(handle)?:throw IOException("Native media headers unavailable")
            val length=try{
                DataInputStream(ByteArrayInputStream(metadata)).use{input->
                    fun field():String{
                        val n=input.readInt();if(n !in 0..32768)throw IOException("Native media header limit")
                        val bytes=ByteArray(n);input.readFully(bytes);return bytes.toString(Charsets.UTF_8)
                    }
                    code=input.readInt()
                    val size=input.readLong()
                    onProtocol(field());currentUri=Uri.parse(field())
                    val count=input.readInt()
                    if(count !in 0..256)throw IOException("Native media header count")
                    val h=linkedMapOf<String,MutableList<String>>()
                    repeat(count){val key=field();h.getOrPut(key){mutableListOf()}.add(field())}
                    if(input.available()==16){
                        val headersWait=input.readLong()
                        val admission=input.readLong()
                        if(headersWait<0 || admission<0)throw IOException("Invalid native media timing")
                        onNativeOpenTiming?.invoke(admission,headersWait)
                    }
                    if(input.available()!=0)throw IOException("Native media trailing metadata")
                    headers=h
                    size
                }
            }finally{metadata.fill(0)}
            if(code !in 200..299)throw HttpDataSource.InvalidResponseCodeException(
                code,"Native media HTTP response",null,headers,dataSpec,ByteArray(0))
            opened=true;transferStarted(dataSpec)
            return length
        }catch(error:Throwable){
            try{close()}catch(closeError:Throwable){if(closeError!==error)error.addSuppressed(closeError)}
            throw error
        }
    }
    override fun read(buffer:ByteArray,offset:Int,length:Int):Int{
        if(length==0)return 0
        checkInterrupted()
        val count=NativePlanRHttp.read(handle,buffer,offset,minOf(length,64*1024))
        // A cancelled JNI read can also leave the Java interrupt flag set.
        // Preserve the native terminal code before propagating cancellation.
        if(count<=0 && count!=-5) nativeSpans?.readError=count
        checkInterrupted()
        if(count==-5)return C.RESULT_END_OF_INPUT
        if(count<=0)throw failure(count.toLong())
        bytesTransferred(count)
        return count
    }
    override fun close(){
        val old=handle
        if(old>0L){
            val retired=if(nativeSpans==null) NativePlanRHttp.close(old)
                else NativePlanRHttp.closeTimed(old,nativeSpans.words)
            if(!retired)throw IOException("Native media retirement unconfirmed")
        }
        handle=0;currentUri=null;headers=emptyMap();code=-1
        if(opened){opened=false;transferEnded()}
    }
}

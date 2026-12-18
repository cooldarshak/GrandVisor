package app.grandvisor

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Lossless, bounded streaming. No compression runs during a measured window. */
internal object PlanJDiagnosticCompression {
    const val RAW_TRACE_MAX=1024L*1024*1024
    // Allow worst-case deflate overhead without relaxing the raw ceiling.
    const val COMPRESSED_TRACE_MAX=RAW_TRACE_MAX+2L*1024*1024
    const val RAW_LOG_MAX=6L*1024*1024
    const val COMPRESSED_LOG_MAX=RAW_LOG_MAX+64L*1024
    data class Digest(val bytes:Long,val sha256:String)
    data class Proof(val raw:Digest,val compressed:Digest)
    fun gzip(out:OutputStream):GZIPOutputStream=object:GZIPOutputStream(out,64*1024){
        init{def.setLevel(Deflater.BEST_SPEED)}
    }
    fun digest(input:InputStream,limit:Long,output:OutputStream?=null,checkActive:()->Unit={}):Digest{
        require(limit>0)
        val md=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(64*1024)
        var bytes=0L
        while(true){
            checkActive()
            val n=input.read(buffer);if(n<0)break
            check(n>0){"Empty stream read"}
            bytes+=n;check(bytes<=limit){"Diagnostic stream exceeds size limit"}
            md.update(buffer,0,n);output?.write(buffer,0,n)
        }
        check(bytes>0){"Empty diagnostic stream"}
        return Digest(bytes,md.digest().joinToString(""){"%02x".format(it.toInt() and 255)})
    }
    fun verify(open:()->InputStream,raw:Digest,compressedLimit:Long,checkActive:()->Unit={}):Proof{
        val compressed=open().use{digest(it,compressedLimit,checkActive=checkActive)}
        val decoded=open().use{stream->GZIPInputStream(stream,64*1024).use{
            digest(it,raw.bytes,checkActive=checkActive)
        }}
        check(decoded==raw){"GZIP round-trip byte count or SHA-256 mismatch"}
        return Proof(raw,compressed)
    }
}

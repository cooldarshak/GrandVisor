package app.grandvisor

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Small durable rollback marker for a multi-topic opening snapshot. The
 * ordered worker is the sole owner. Crash recovery never interprets a
 * partially appended subscription snapshot as a completed opening state. */
internal class LiveRecordingTransaction(private val file:File) {
    private val journal=File(file.parentFile,"recording.snapshot.rollback")
    private val stage=File(file.parentFile,"recording.snapshot.rollback.tmp")
    fun recover(){
        if(stage.exists()&&!stage.delete())throw IOException("Cannot retire live snapshot staging")
        if(!journal.exists())return
        val length=journal.length()
        if(length !in 1L..24L)throw IOException("Invalid live snapshot rollback marker")
        val keep=journal.readText(Charsets.US_ASCII).trim().toLongOrNull()
            ?:throw IOException("Invalid live snapshot rollback offset")
        if(!file.isFile||keep<0L||keep>file.length())throw IOException("Live snapshot rollback target missing")
        RandomAccessFile(file,"rw").use{it.setLength(keep);it.fd.sync()}
        if(!journal.delete())throw IOException("Cannot retire live snapshot rollback marker")
    }
    fun begin(offset:Long){
        require(offset>=0L&&file.isFile&&file.length()==offset)
        check(!journal.exists())
        FileOutputStream(stage).use{out->
            out.write(offset.toString().toByteArray(Charsets.US_ASCII))
            out.fd.sync()
        }
        Files.move(stage.toPath(),journal.toPath(),StandardCopyOption.ATOMIC_MOVE)
    }
    fun commit(){
        // Sync actual snapshot before removing its rollback marker. This
        // does not run on the UI or socket owner, only on subscription.
        RandomAccessFile(file,"rw").use{it.fd.sync()}
        if(!journal.delete())throw IOException("Cannot commit live snapshot rollback marker")
    }
    fun fresh(header:String,write:(java.io.Writer)->Unit){
        check(!journal.exists())
        val temp=File(file.parentFile,"recording.snapshot.new")
        try{
            FileOutputStream(temp).use{raw->
                val out=raw.bufferedWriter(Charsets.UTF_8)
                out.write(header)
                write(out)
                out.flush()
                raw.fd.sync()
            }
            Files.move(temp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        }finally{temp.delete()}
    }
    fun cleanupFresh(){
        val temp=File(file.parentFile,"recording.snapshot.new")
        if(temp.exists()&&!temp.delete())throw IOException("Cannot retire live snapshot temporary")
    }
}

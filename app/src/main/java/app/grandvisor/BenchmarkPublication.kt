package app.grandvisor

import android.content.ContentValues
import android.content.Context
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Publish only after reading every byte back, including the ZIP central directory. */
internal object BenchmarkPublication {
    fun write(context:Context, name:String, type:String, emit:(OutputStream)->Unit):String =
        publish(context,name,type,"Download/Pitwall/Benchmark/PlanR/",emit).first

    const val A12_FOLDER = "Download/Pitwall/"

    fun writeA12(context:Context, name:String, emit:(OutputStream)->Unit):android.net.Uri =
        publish(context,name,"application/zip",A12_FOLDER,emit).second

    private fun publish(context:Context, name:String, type:String, folder:String,
                        emit:(OutputStream)->Unit):Pair<String,android.net.Uri> {
        val resolver=context.contentResolver
        val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,name)
            put(MediaStore.MediaColumns.MIME_TYPE,type)
            put(MediaStore.MediaColumns.RELATIVE_PATH,folder)
            put(MediaStore.MediaColumns.IS_PENDING,1)
        }))
        try {
            val expected=MessageDigest.getInstance("SHA-256")
            DigestOutputStream(checkNotNull(resolver.openOutputStream(uri,"w")),expected).use(emit)
            val digest=expected.digest()
            checkNotNull(resolver.openInputStream(uri)).use {
                check(PlanA22Zip.verifyArchive(it,digest)) { "Benchmark publication readback mismatch" }
            }
            check(resolver.update(uri,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null)==1)
            return digest.joinToString("") { "%02x".format(it.toInt() and 255) } to uri
        } catch (failure:Exception) {
            runCatching { resolver.delete(uri,null,null) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    fun terminalToken(report:JSONObject):String? {
        if (report.optString("result") !in setOf("INCOMPLETE","COMPLETE_SCREEN_ONLY","COMPLETE_WITH_UNVERIFIED_PAIRS"))
            return null
        return report.optString("token").takeIf { it.matches(Regex("[0-9a-f-]{36}")) }
    }

    @JvmStatic fun exportReplay(context:Context,expectedToken:String):String {
        // Read one committed snapshot. A reader in the main process must never
        // remove a pending AtomicFile write in the playback worker.
        val bytes=File(context.filesDir,"a23-last.json").inputStream().use { input ->
            val size=input.channel.size()
            require(size in 1L..8L*1024*1024)
            val data=ByteArray(size.toInt())
            java.io.DataInputStream(input).readFully(data)
            data
        }
        val token=checkNotNull(terminalToken(JSONObject(bytes.toString(Charsets.UTF_8))))
        check(token==expectedToken) { "Saved comparison changed" }
        val events=File(context.filesDir,"a23-$token-events.log")
        val name="GrandVisor-A23-player-${SystemClock.elapsedRealtime()}.zip"
        write(context,name,"application/zip") { stream ->
            ZipOutputStream(stream).use { zip ->
                zip.putNextEntry(ZipEntry("summary.json"))
                zip.write(bytes)
                zip.closeEntry()
                if (events.isFile) {
                    zip.putNextEntry(ZipEntry("events.log"))
                    events.inputStream().use { it.copyTo(zip,64*1024) }
                    zip.closeEntry()
                }
            }
        }
        return name
    }
}

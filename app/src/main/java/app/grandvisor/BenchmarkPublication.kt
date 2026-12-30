package app.grandvisor

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.SystemClock
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.io.InputStream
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
        a12Snapshot(context.cacheDir,emit,{ size,matches ->
            val resolver=context.contentResolver
            val downloads=MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val stem=name.removeSuffix(".zip")
            require(stem.matches(Regex("GrandVisor-A12-[0-9a-f-]{36}")))
            val columns=arrayOf(MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.SIZE)
            // MediaStore itself is the durable index. Only inspect published
            // files for this run, including Android's numbered conflict suffix.
            val where="${columns[1]} LIKE ? AND ${columns[2]}=? AND ${columns[3]}=? AND "+
                "${MediaStore.MediaColumns.IS_PENDING}=0 AND ${MediaStore.MediaColumns.IS_TRASHED}=0"
            val allowed=Regex(Regex.escape(stem)+"""( \([0-9]+\))?\.zip""")
            checkNotNull(resolver.query(downloads,columns,where,arrayOf("$stem%.zip",A12_FOLDER,context.packageName),
                "${columns[0]} DESC")).use { cursor ->
                var found:android.net.Uri?=null
                var checked=0
                while (found==null && checked++<32 && cursor.moveToNext()) {
                    if (!allowed.matches(cursor.getString(1)) || cursor.getString(2)!=A12_FOLDER ||
                        cursor.getString(3)!=context.packageName || cursor.getLong(4)>0 && cursor.getLong(4)!=size) continue
                    val uri=ContentUris.withAppendedId(downloads,cursor.getLong(0))
                    try {
                        if (checkNotNull(resolver.openInputStream(uri)).use(matches)) found=uri
                    } catch (_:Exception) {
                        // Removed or unreadable since the query. Never modify an old row.
                    }
                }
                found
            }
        }) { snapshot ->
            publish(context,name,"application/zip",A12_FOLDER) { output ->
                snapshot.inputStream().use { it.copyTo(output,64*1024) }
            }.second
        }

    /** Both entry points run on IO. Serialize lookup plus publication, consume
     * history once, and bound memory even for multi-round qualification. */
    private val a12Lock=Any()
    internal fun <T:Any> a12Snapshot(cache:File, emit:(OutputStream)->Unit,
                                    lookup:(Long,(InputStream)->Boolean)->T?, create:(File)->T):T =
        synchronized(a12Lock) {
            val snapshot=File.createTempFile("a12-export-",".tmp",cache)
            try {
                val expected=MessageDigest.getInstance("SHA-256")
                DigestOutputStream(snapshot.outputStream(),expected).use(emit)
                val digest=expected.digest()
                // A provider may deny metadata queries even though it accepts
                // new downloads. A lookup failure must not lose the export.
                val existing = try {
                    lookup(snapshot.length()) { PlanA22Zip.verifyArchive(it,digest) }
                } catch (cancelled:java.util.concurrent.CancellationException) {
                    throw cancelled
                } catch (_:java.io.IOException) {
                    null
                } catch (_:RuntimeException) {
                    null
                }
                existing ?: create(snapshot)
            } finally {
                snapshot.delete()
            }
        }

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

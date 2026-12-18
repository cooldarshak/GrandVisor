package app.grandvisor

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import java.io.InputStream
import org.json.JSONObject

/** Best-effort duplicate detection for sealed transport attempts only. It is
 * not an atomic insert-if-absent and never modifies an existing public file. */
internal object PlanVTransportAttemptExport {
    private const val PATH="Download/Pitwall/Benchmark/PlanR/"
    private const val MAX_CANDIDATES=32

    fun exactBytes(input:InputStream, expected:ByteArray):Boolean {
        val buffer=ByteArray(8192)
        var position=0
        while(position<expected.size) {
            val count=input.read(buffer,0,minOf(buffer.size,expected.size-position))
            if(count<0)return false
            if(count==0) {
                val byte=input.read()
                if(byte<0 || byte!=(expected[position].toInt() and 255))return false
                position++
            } else {
                for(i in 0 until count)if(buffer[i]!=expected[position+i])return false
                position+=count
            }
        }
        return input.read()==-1
    }

    fun alreadySaved(context:Context,run:Long,index:Int,record:JSONObject):Boolean = runCatching {
        val name="pitwall-plan-r-$run-transport-${index+1}.json"
        val expected=record.toString(2).toByteArray(Charsets.UTF_8)
        val columns=arrayOf(MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.IS_PENDING)
        val selection="${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=? AND " +
            "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME}=? AND ${MediaStore.MediaColumns.IS_PENDING}=0"
        val resolver=context.contentResolver
        resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,columns,selection,arrayOf(name,PATH,context.packageName),null)?.use { cursor ->
            var inspected=0
            while(inspected++<MAX_CANDIDATES && cursor.moveToNext()) {
                if(cursor.getString(1)!=name || cursor.getString(2)!=PATH || cursor.getString(3)!=context.packageName || cursor.getInt(4)!=0)continue
                val uri=ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI,cursor.getLong(0))
                val matches=resolver.openInputStream(uri)?.use { exactBytes(it,expected) } ?: false
                if(matches)return@runCatching true
            }
        }
        false
    }.getOrDefault(false)
}

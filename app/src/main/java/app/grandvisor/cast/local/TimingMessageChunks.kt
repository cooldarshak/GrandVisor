package app.grandvisor.cast.local

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import org.json.JSONObject

/** Bounded optional timing messages, independently discardable without stopping video playback. */
internal object TimingMessageChunks {
    private const val CHUNK_BYTES = 16_000
    private const val MAX_BYTES = 128_000
    private fun encodedBytes(message: JSONObject):ByteArray = message.toString().toByteArray(Charsets.UTF_8).also {
        require(it.size <= MAX_BYTES) { "Timing display exceeds the bounded protocol budget" }
    }
    /** In-process Presentation shares the same bounded envelope without base64
     * splitting/JSON reassembly. This method is not used for network input. */
    fun validateLocal(message:JSONObject) { encodedBytes(message); require(message.optString("kind")!="chunk") }
    fun split(message: JSONObject): List<JSONObject> {
        val bytes = encodedBytes(message)
        if (bytes.size <= 30_000) return listOf(message)
        val id = UUID.randomUUID().toString()
        val count = (bytes.size + CHUNK_BYTES - 1) / CHUNK_BYTES
        return (0 until count).map { index -> JSONObject().put("kind", "chunk").put("id", id)
            .put("index", index).put("count", count)
            .put("data", Base64.getEncoder().encodeToString(bytes.copyOfRange(index * CHUNK_BYTES, minOf(bytes.size, (index + 1) * CHUNK_BYTES)))) }
    }
    class Assembler(private val nowMs: () -> Long) {
        private var id = ""
        private var expected = 0
        private var count = 0
        private var started = 0L
        private var bytes = ByteArrayOutputStream()
        fun clear() { id = ""; expected = 0; count = 0; bytes = ByteArrayOutputStream() }
        fun accept(message: JSONObject): JSONObject? {
            if (message.optString("kind") != "chunk") {
                clear()
                require(message.toString().toByteArray(Charsets.UTF_8).size<=30_000)
                return message
            }
            try {
            val nextId = (message.opt("id") as? String).also { require(!it.isNullOrBlank() && it.length <= 64) }!!
            val index = exactInt(message,"index")
            val nextCount = exactInt(message,"count").also { require(it in 1..8) }
            require(index in 0 until nextCount)
            if (index == 0) { clear(); id = nextId; count = nextCount; started = nowMs() }
            require(id == nextId && count == nextCount && index == expected && nowMs() - started in 0..5_000) { "Stale or incomplete timing message" }
            val encoded = message.getString("data").also { require(it.length <= 21_336) }
            val part = Base64.getDecoder().decode(encoded)
            require(part.isNotEmpty() && part.size <= CHUNK_BYTES && bytes.size() + part.size <= MAX_BYTES)
            bytes.write(part); expected++
            if (expected != count) return null
            val result = JSONObject(bytes.toString("UTF-8")); clear()
            return result
            } catch(error:Exception){clear();throw error}
        }
        private fun exactInt(message:JSONObject,key:String):Int{
            val value=(message.opt(key) as? Number)?.toDouble()?:throw IllegalArgumentException("Invalid chunk identity")
            require(value.isFinite()&&value in 0.0..8.0&&value==kotlin.math.floor(value))
            return value.toInt()
        }
    }
}

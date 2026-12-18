package app.grandvisor.tiled

import java.util.concurrent.ConcurrentHashMap

/** M75 clear finite archive experiment. The baseline comes only from an
 * already rendering composed hardware decoder on the same local route.
 * No codec is selected or forced here. Exact candidate admission is separate
 * from physical presentation and memory acceptance. */
internal object ClearCompactAtlasTrial {
    data class SourceKey(val label: String, val parameterSets: String, val formatId: String?,
                         val width: Int, val height: Int, val bitrate: Int)

    data class Baseline(val sources: List<SourceKey>, val width: Int, val height: Int,
                        val rate: Double, val speed: Float, val codec: String) {
        fun matches(actual: List<SourceKey>?, baselineWidth: Int, baselineHeight: Int,
                    actualRate: Double): Boolean =
            sources.size in 2..8 && actual == sources && width > 0 && height > 0 &&
                width == baselineWidth && height == baselineHeight &&
                rate.isFinite() && rate > 0.0 && actualRate == rate &&
                speed.isFinite() && speed in 0.5f..1.5f && codec.isNotBlank()
    }

    data class CodecProof(val codec: String, val parameterSets: String)
    private class Entry(val proof: CodecProof) {
        @Volatile var configured = false
    }
    private val entries = ConcurrentHashMap<Long, Entry>()
    fun register(session: Long, proof: CodecProof) {
        require(session > 0 && proof.codec.isNotBlank() && proof.parameterSets.matches(Regex("[0-9a-f]{64}")))
        check(entries.putIfAbsent(session, Entry(proof)) == null)
    }
    fun expected(session: Long?): CodecProof? = session?.let { entries[it]?.proof }
    fun accepts(proof: CodecProof, name: String, hardware: Boolean, protected: Boolean,
                surface: Boolean, parameterSets: String?): Boolean =
        hardware && !protected && surface && name == proof.codec && parameterSets == proof.parameterSets
    fun configured(session: Long, proof: CodecProof) {
        entries[session]?.takeIf { it.proof == proof }?.configured = true
    }
    fun isConfigured(session: Long): Boolean = entries[session]?.configured == true
    fun retire(session: Long) { entries.remove(session) }
}

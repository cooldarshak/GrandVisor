package app.grandvisor.tiled

import java.security.MessageDigest

/** Only raw clear VPS/SPS/PPS identities; never samples, encryption metadata,
 * URLs or entitlement. Session-specific representation identity cannot be
 * confused with the previous archive's asynchronous codec creation. */
internal object ClearAtlasCodecIdentity {
    private const val PREFIX = "archive-grid-"
    private val hashPattern = Regex("(vps|sps|pps):[0-9a-f]{64}")
    fun representationId(session: Long): String {
        require(session > 0)
        return PREFIX + session
    }
    fun session(id: String?): Long? {
        if (id == null || !id.startsWith(PREFIX)) return null
        val tail = id.removePrefix(PREFIX)
        val value = tail.toLongOrNull()?.takeIf { it > 0L } ?: return null
        return value.takeIf { representationId(it) == id }
    }
    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            for (b in bytes) { val x = b.toInt() and 255; append(digits[x ushr 4]); append(digits[x and 15]) }
        }
    }
    fun nalFingerprint(type: Int, bytes: ByteArray): String {
        val kind = when (type) { 32 -> "vps"; 33 -> "sps"; 34 -> "pps"; else -> error("Not a parameter set") }
        return "$kind:${hex(MessageDigest.getInstance("SHA-256").digest(bytes))}"
    }
    fun fingerprint(values: List<String>): String? {
        // Exactly one of each for the current verified clear atlas path.
        if (values.size != 3 || values.any { !hashPattern.matches(it) } ||
            values.map { it.substringBefore(':') }.toSet() != setOf("vps","sps","pps")) return null
        return hex(MessageDigest.getInstance("SHA-256")
            .digest(values.sorted().joinToString("\n").toByteArray(Charsets.US_ASCII)))
    }
}

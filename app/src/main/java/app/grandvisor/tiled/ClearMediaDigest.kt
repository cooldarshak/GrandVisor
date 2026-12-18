package app.grandvisor.tiled

import java.security.MessageDigest
import java.util.Base64

/** Pure shared digest for exact source admission; usable by the real JVM reference. */
internal object ClearMediaDigest {
    fun digest(bytes:ByteArray):String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
}

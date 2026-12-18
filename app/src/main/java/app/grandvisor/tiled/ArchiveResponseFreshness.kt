package app.grandvisor.tiled

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** Freshness for the private, session-scoped archive cache. Only explicit origin lifetimes apply. */
internal object ArchiveResponseFreshness {
    enum class Outcome {
        FRESH, EXPIRED, MISSING_LIFETIME, INVALID_HEADERS, CACHE_CONTROL_DENIED,
        UNSUPPORTED_VARIANT, COOKIE_SET, URI_MISMATCH, NOT_REQUESTED;

        val counterName: String get() = "PLAYLIST_STORE_NO_FRESHNESS_$name"
    }

    data class Decision(val outcome: Outcome, val ttlMs: Long = 0)

    private val allowedVariants = setOf("accept-encoding", "user-agent", "ascendontoken", "entitlementtoken")

    fun evaluate(headers: Map<String, List<String>>, receivedWallTimeMs: Long = System.currentTimeMillis(),
                 responseDelayMs: Long = 0): Decision {
        fun header(name: String) = headers.entries.filter { it.key.equals(name, ignoreCase = true) }
            .flatMap { it.value }
        if (header("Set-Cookie").isNotEmpty()) return Decision(Outcome.COOKIE_SET)
        if (header("Vary").flatMap { it.split(',') }.any { it.trim().lowercase(Locale.ROOT) !in allowedVariants }) {
            return Decision(Outcome.UNSUPPORTED_VARIANT)
        }
        val directives = splitDirectives(header("Cache-Control").joinToString(","))
            ?: return Decision(Outcome.INVALID_HEADERS)
        fun directiveName(directive: String) = directive.substringBefore('=').trim().lowercase(Locale.ROOT)
        if (directives.any { directiveName(it) in setOf("no-cache", "no-store") } ||
            header("Pragma").any { it.contains("no-cache", true) }) return Decision(Outcome.CACHE_CONTROL_DENIED)

        val maxAges = directives.filter { directiveName(it) == "max-age" }
        val expires = header("Expires")

        val dates = header("Date")
        val responseDate = if (dates.isEmpty()) receivedWallTimeMs else
            dates.singleOrNull()?.let(::parseHttpDate) ?: return Decision(Outcome.INVALID_HEADERS)
        if (maxAges.isEmpty() && expires.isEmpty()) {
            val ages = header("Age")
            if (ages.isNotEmpty() && ages.singleOrNull()?.trim()?.let(::deltaMillis) == null)
                return Decision(Outcome.INVALID_HEADERS)
            return Decision(Outcome.MISSING_LIFETIME)
        }
        val lifetime = if (maxAges.isNotEmpty()) {
            maxAges.singleOrNull()?.substringAfter('=', "")?.trim()?.removeSurrounding("\"")
                ?.let(::deltaMillis) ?: return Decision(Outcome.INVALID_HEADERS)
        } else {
            val expiry = expires.singleOrNull()?.let(::parseHttpDate) ?: return Decision(Outcome.INVALID_HEADERS)
            (expiry - responseDate).coerceAtLeast(0)
        }
        val ages = header("Age")
        val age = if (ages.isEmpty()) 0L else
            ages.singleOrNull()?.trim()?.let(::deltaMillis) ?: return Decision(Outcome.INVALID_HEADERS)
        val delay = responseDelayMs.coerceAtLeast(0)
        val correctedAge = maxOf((receivedWallTimeMs - responseDate).coerceAtLeast(0),
            age + minOf(delay, Long.MAX_VALUE - age))
        val ttl = (lifetime - minOf(correctedAge, lifetime)).coerceAtMost(FiniteArchiveMetadataReuse.MAX_TTL)
        return if (ttl == 0L) Decision(Outcome.EXPIRED) else Decision(Outcome.FRESH, ttl)
    }

    private fun deltaMillis(value: String): Long? {
        if (value.isEmpty() || value.any { it !in '0'..'9' }) return null
        val seconds = value.toLongOrNull() ?: return null
        return seconds.coerceAtMost(Long.MAX_VALUE / 1_000) * 1_000
    }

    private fun parseHttpDate(value: String): Long? = try {
        ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        null
    }

    private fun splitDirectives(value: String): List<String>? {
        val directives = mutableListOf<String>()
        var start = 0
        var quoted = false
        var escaped = false
        for ((index, char) in value.withIndex()) {
            when {
                escaped -> escaped = false
                quoted && char == '\\' -> escaped = true
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> {
                    directives.add(value.substring(start, index).trim())
                    start = index + 1
                }
            }
        }
        if (quoted || escaped) return null
        directives.add(value.substring(start).trim())
        return directives
    }
}

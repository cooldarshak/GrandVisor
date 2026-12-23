package app.grandvisor.tiled

import app.grandvisor.tiled.ArchiveResponseFreshness.Outcome
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Test

class ArchiveResponseFreshnessTest {
    private val now = Instant.parse("2026-12-16T12:00:10Z").toEpochMilli()
    private val expires = mapOf("Expires" to listOf("Wed, 16 Dec 2026 12:00:30 GMT"))
    private val dated = expires + ("Date" to listOf("Wed, 16 Dec 2026 12:00:00 GMT"))

    @Test fun explicitExpiresPreservesTheRemainingLifetime() {
        assertEquals(20_000L, ArchiveResponseFreshness.evaluate(expires, now).ttlMs)
        assertEquals(20_000L, ArchiveResponseFreshness.evaluate(dated, now).ttlMs)
        assertEquals(9_000L, ArchiveResponseFreshness.evaluate(dated + ("Age" to listOf("20")), now, 1_000).ttlMs)
        assertEquals(Outcome.EXPIRED, ArchiveResponseFreshness.evaluate(dated, now + 21_000).outcome)
    }

    @Test fun explicitCacheControlOverridesExpires() {
        assertEquals(Outcome.EXPIRED, ArchiveResponseFreshness.evaluate(
            expires + ("Cache-Control" to listOf("private, max-age=0")), now).outcome)
        assertEquals(4_000L, ArchiveResponseFreshness.evaluate(
            dated + ("Cache-Control" to listOf("max-age=14")), now).ttlMs)
        assertEquals(Outcome.INVALID_HEADERS, ArchiveResponseFreshness.evaluate(
            expires + ("Cache-Control" to listOf("max-age=60, max-age=90")), now).outcome)
    }

    @Test fun nativeCorsAndRangeVariantsRequireWireProof() {
        val headers = dated + ("Vary" to listOf(
            "Origin, Access-Control-Request-Method, Access-Control-Request-Headers", "Range, Accept-Encoding"))
        val wireRange = "bytes=32-63"
        fun proof(origin: List<String> = emptyList(), actualRange: String = wireRange): Set<String> =
            ArchiveResponseFreshness.attestNativeSelectors({ name ->
                when (name) {
                    "origin" -> origin
                    "range" -> listOf(actualRange)
                    else -> emptyList()
                }
            }, wireRange)

        fun evaluate(values: Map<String, List<String>>, binding: Set<String> = emptySet()) =
            ArchiveResponseFreshness.evaluate(values, now, boundRequestVariants = binding).outcome
        assertEquals(Outcome.UNSUPPORTED_VARIANT, evaluate(headers))
        assertEquals(Outcome.FRESH, evaluate(headers, proof()))
        assertEquals(Outcome.UNSUPPORTED_VARIANT, evaluate(headers, proof(listOf("https://fixture.invalid"))))
        assertEquals(Outcome.UNSUPPORTED_VARIANT, evaluate(headers, proof(actualRange = "bytes=16-63")))
        assertEquals(Outcome.UNSUPPORTED_VARIANT, evaluate(headers + ("Vary" to listOf("*")), proof()))
        assertEquals(Outcome.UNSUPPORTED_VARIANT, evaluate(headers + ("Vary" to listOf("x-unbound")), proof()))
        assertEquals(Outcome.CACHE_CONTROL_DENIED, evaluate(headers + ("Cache-Control" to listOf("no-store")), proof()))
        assertEquals(Outcome.COOKIE_SET, evaluate(headers + ("Set-Cookie" to listOf("id=fixture")), proof()))
        assertEquals(listOf("origin", "*", "other(1)"),
            ArchiveResponseFreshness.diagnosticVary(listOf("Origin, *, x-server-private-name")))
    }

    @Test fun malformedUnscopedAndUncacheableResponsesStayOnTheNetwork() {
        assertEquals(Outcome.MISSING_LIFETIME, ArchiveResponseFreshness.evaluate(
            mapOf("Cache-Control" to listOf("foo=\"ignored, max-age=30, also ignored\"")), now).outcome)
        assertEquals(Outcome.INVALID_HEADERS, ArchiveResponseFreshness.evaluate(
            expires + ("Date" to listOf("bad")), now).outcome)
        assertEquals(Outcome.INVALID_HEADERS, ArchiveResponseFreshness.evaluate(
            expires + ("Expires" to listOf("0")), now).outcome)
        assertEquals(Outcome.UNSUPPORTED_VARIANT, ArchiveResponseFreshness.evaluate(
            expires + ("Vary" to listOf("Authorization")), now).outcome)
        assertEquals(Outcome.COOKIE_SET, ArchiveResponseFreshness.evaluate(
            expires + ("Set-Cookie" to listOf("fixture")), now).outcome)
        assertEquals(Outcome.CACHE_CONTROL_DENIED, ArchiveResponseFreshness.evaluate(
            expires + ("Cache-Control" to listOf("private, no-cache = \"ETag, Date\"")), now).outcome)
    }
}

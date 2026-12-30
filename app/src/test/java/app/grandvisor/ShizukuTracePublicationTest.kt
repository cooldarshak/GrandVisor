package app.grandvisor

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuTracePublicationTest {
    @Test fun lookupFailureNeverDiscardsOrRepeatsACompletedExport() {
        val queries: List<() -> String?> = listOf(
            { throw SecurityException("query denied") }, { null }, { "" },
            { java.io.Closeable { throw IOException("cursor close") }.use { "trace (1)" } },
            { "trace (2)" },
        )
        queries.forEachIndexed { i, query ->
            val sequence = mutableListOf<String>()
            val published = publishVerifiedTrace("trace", { sequence.add("publish") },
                { sequence.add("delete") }, { sequence.add("query"); query() }) {
                sequence.add("verify")
                123L
            }
            assertEquals(listOf("verify", "publish", "query"), sequence)
            assertEquals((if (i == queries.lastIndex) "trace (2)" else "trace") to 123L, published)
        }
    }

    @Test fun failedCloseAndConflictingContentAreDiscardedBeforePublication() {
        for (failClose in listOf(true, false)) {
            var discarded = 0
            var published = 0
            val failure = runCatching {
                publishVerifiedTrace("trace", { ++published; true }, { ++discarded }, { error("unexpected query") }) {
                    object : ByteArrayOutputStream() {
                        override fun close() { if (failClose) throw IOException("close") }
                    }.use { it.write(42) }
                    check(false) { "hash mismatch" }
                }
            }.exceptionOrNull()
            assertTrue(if (failClose) failure is IOException else failure?.message == "hash mismatch")
            assertEquals(0, published)
            assertEquals(1, discarded)
        }
    }

    @Test fun refusedPublicationCleansUpOnlyThePendingEntry() {
        var discarded = 0
        val result = runCatching {
            publishVerifiedTrace("trace", { false }, { ++discarded }, { error("unexpected query") }) { 23 }
        }
        assertEquals("Trace publication failed", result.exceptionOrNull()?.message)
        assertEquals(1, discarded)
    }
}

package app.grandvisor

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class PlanJDiagnosticCompressionTest {
    @Test fun compressedReportsUseRegisteredFixedAndLegacyProfilesOnly() {
        fun allowed(id: String) = PlanJCompressedLogs.eligible("pitwall-sample.log.txt", "Download/Pitwall/Benchmark/$id/")
        assertTrue(allowed("J-TV-08"))
        assertTrue(allowed("J-MOB-08"))
        assertFalse(allowed("J-TV-07"))
        assertFalse(allowed("J-MOB-09"))
        assertFalse(allowed("other/J-TV-00"))
    }
    private val raw=ByteArray(512*1024){(it%17).toByte()}
    private fun archive(data:ByteArray):ByteArray{
        val out=ByteArrayOutputStream()
        PlanJDiagnosticCompression.gzip(out).use{it.write(data)}
        return out.toByteArray()
    }
    @Test fun roundTripPreservesRawAndCompressedIdentity(){
        val gz=archive(raw)
        val expected=PlanJDiagnosticCompression.digest(raw.inputStream(),raw.size.toLong())
        val proof=PlanJDiagnosticCompression.verify({gz.inputStream()},expected,PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX)
        assertEquals(expected,proof.raw)
        assertEquals(gz.size.toLong(),proof.compressed.bytes)
        assertTrue(gz.size<raw.size/10)
        assertNotEquals(expected.sha256,proof.compressed.sha256)
    }
    @Test fun corruptTruncatedOversizeOrWrongRawRejected(){
        val gz=archive(raw)
        val expected=PlanJDiagnosticCompression.digest(raw.inputStream(),raw.size.toLong())
        for(data in listOf(gz.copyOf(gz.size-1),gz.copyOf().apply{this[0]=0},archive(raw+1.toByte()))){
            assertTrue(runCatching{PlanJDiagnosticCompression.verify({data.inputStream()},expected,PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX)}.isFailure)
        }
        assertTrue(runCatching{PlanJDiagnosticCompression.verify({gz.inputStream()},expected.copy(sha256="0".repeat(64)),PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX)}.isFailure)
        assertTrue(runCatching{PlanJDiagnosticCompression.verify({gz.inputStream()},expected,1)}.isFailure)
    }
    @Test fun cancellationDuringVerificationDoesNotQualify(){
        val gz=archive(raw)
        val expected=PlanJDiagnosticCompression.digest(raw.inputStream(),raw.size.toLong())
        assertTrue(runCatching{PlanJDiagnosticCompression.verify({gz.inputStream()},expected,PlanJDiagnosticCompression.COMPRESSED_TRACE_MAX){error("cancelled")}}.isFailure)
    }
}

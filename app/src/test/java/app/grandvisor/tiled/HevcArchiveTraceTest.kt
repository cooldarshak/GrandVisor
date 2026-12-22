package app.grandvisor.tiled

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HevcArchiveTraceTest {
    @Test fun sidxRecordsExactExtentsAndSapWithoutOverreadingTruncatedInput() {
        val bytes = java.nio.ByteBuffer.allocate(64)
            .putInt(44).putInt(0x73696478).putInt(0).putInt(1).putInt(50_000)
            .putInt(100).putInt(0).putShort(0).putShort(1).putInt(20).putInt(96_000)
            .putInt(0x90000000.toInt()).array()
        val receipt = HevcArchiveTrace.segmentIndex(bytes)
        assertTrue(receipt.contains("44:20:100:96000:0:1:1:0:true"))
        assertTrue(receipt.contains("boxStart=0 boxEnd=44 firstOffset=0 bodyBytes=64"))
        assertTrue(HevcArchiveTrace.segmentIndex(bytes.copyOf(58)).endsWith(":false"))
        assertTrue(HevcArchiveTrace.segmentIndex(bytes.copyOf(30)) == "INVALID")
    }

    @Test fun transportEvidenceKeepsCacheAndRangeFactsWithoutRawCredentialsOrIdentifiers() {
        val line = HevcArchiveTrace.headers(mapOf(
            null to listOf("HTTP/2 206"),
            "Cache-Control" to listOf("public, max-age=120, private=\"accountId-value\""),
            "Content-Range" to listOf("bytes 100-199/400"),
            "Content-Type" to listOf("video/mp4; boundary=private-value"),
            "ETag" to listOf("\"object-fingerprint\""),
            "Authorization" to listOf("Bearer private-auth"),
            "Set-Cookie" to listOf("auth=private-cookie"),
            "Location" to listOf("https://video.invalid/archive?session=private-session"),
            "X-Arbitrary" to listOf("private-header"),
        ))
        assertTrue(line.contains("cache-control=public,max-age=120"))
        assertTrue(line.contains("content-range=bytes:100-199/400"))
        assertTrue(line.contains("content-type=video/mp4"))
        assertTrue(line.contains("etag"))
        assertFalse(line.contains("private-"))
        assertFalse(line.contains("object-fingerprint"))
        assertFalse(line.contains("https://"))
    }

    @Test fun playbackShapeFindsNestedFieldsWithoutLoggingValues() {
        val streams = JSONArray().put(JSONObject().put("url", "https://video.invalid/?token=private")
            .put("isSecure", true)).put(JSONObject().put("alternatives", JSONArray().put("private-path")))
        val json = JSONObject().put("resultObj", JSONObject().put("streams", streams))
        val line = HevcArchiveTrace.jsonShape(json)
        assertTrue(line.contains("response.resultObj.streams:array(2)"))
        assertTrue(line.contains("response.resultObj.streams[].url:string"))
        assertTrue(line.contains("response.resultObj.streams[].isSecure:boolean"))
        assertTrue(line.contains("response.resultObj.streams[].alternatives:array(1)"))
        assertFalse(line.contains("private"))
        assertFalse(line.contains("https://"))
    }
}

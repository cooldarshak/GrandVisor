package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DmaBufFdInventoryTest {
    private fun record(inode: Long, bytes: Long, exporter: String = "system") =
        "pos:\t0\nflags:\t02000002\nino:\t$inode\nsize:\t$bytes\ncount:\t2\nexp_name:\t$exporter\n"

    @Test fun duplicateImportsAreCountedOnlyOnceAndUnknownIsNotPhysicalZero() {
        val rows = listOf(record(12,4096),record(12,4096),record(15,8192),"ino: 99\npos: 0\n")
        val result = DmaBufFdInventory.collect(rows.size) { rows[it] }
        assertEquals("VISIBLE_FD_SNAPSHOT",result.status)
        assertEquals(2,result.known.size)
        assertTrue(result.fields().contains("dmaBufFdKnownBytes=12288"))
        assertTrue(result.fields().contains("VISIBLE_EXPORTED_SIZE_NOT_RESIDENCY"))
        assertEquals("NO_VISIBLE_IDENTIFIED_BUFFERS",DmaBufFdInventory.collect(1) { rows.last() }.status)
        assertEquals("UNAVAILABLE",DmaBufFdInventory.collect(0) { error("no reads") }.status)
        assertEquals("PARTIAL",DmaBufFdInventory.collect(3) { null }.status)
        assertEquals("PARTIAL",DmaBufFdInventory.collect(600) { "ino: 99\npos: 0\n" }.status)
    }
    @Test fun conflictingInodeAndMissingFieldsCannotBecomeValidAllocation() {
        val rows = listOf(record(12,4096),record(12,8192),record(12,4096),record(15,8192),
            "ino: 13\nexp_name: system\n",null)
        val result = DmaBufFdInventory.collect(rows.size) { rows[it] }
        assertEquals("PARTIAL",result.status)
        assertEquals(listOf(15L),result.known.map { it.inode })
        assertEquals(3,result.unreadable)
        assertNull(DmaBufFdInventory.parse(record(1,1L shl 41)))
        assertNull(DmaBufFdInventory.parse(record(1,10,"private exporter")))
        assertNull(DmaBufFdInventory.parse(record(1,10)+"size: 10\n"))
        var read = 0
        val limited = DmaBufFdInventory.collect(600) { read++; record(it+1L,4096) }
        assertEquals(512,read)
        assertEquals("PARTIAL",limited.status)
        assertTrue(limited.fields().contains("dmaBufFdDetailTruncated=true"))
    }
}

package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcCpuCountersTest {
    @Test fun completedStagesAccumulateIndependentlyAndKeepPriorSnapshotsStable() {
        var now = 10L
        val cpu = AvcCpuCounters { now }
        val baseline = cpu.snapshot()
        cpu.measureCpu(AvcCpuCounters.EXTRACT) { now += 1 }
        cpu.measureCpu(AvcCpuCounters.PACK) { now += 2 }
        cpu.measureCpu(AvcCpuCounters.UNPACK) { now += 3 }
        repeat(2) { cpu.measureCpu(AvcCpuCounters.I420) { now += 4 } }
        cpu.measureCpu(AvcCpuCounters.RENDER) { now += 5 }
        assertTrue(cpu.measureCpu(AvcCpuCounters.SWAP) { now += 6; true })
        assertEquals(0L, baseline.extractCalls)
        assertEquals(0L, baseline.i420Ns)
        assertEquals(AvcCpuCounters.Snapshot(true, 1, 2, 3, 8, 5, 6, 1, 1, 1, 2, 1, 1), cpu.snapshot())
    }

    @Test fun failedOperationsPropagateAndAnUnavailableClockCannotClaimZeroCpu() {
        var now = 8L
        val cpu = AvcCpuCounters { now }
        val failure = IllegalStateException("presentation failed")
        val thrown = assertThrows(IllegalStateException::class.java) {
            cpu.measureCpu(AvcCpuCounters.RENDER) { now += 5; throw failure }
        }
        assertSame(failure, thrown)
        assertEquals(5L, cpu.snapshot().renderNs)
        now = -1L
        cpu.measureCpu(AvcCpuCounters.PACK) { now = 99L }
        assertFalse(cpu.snapshot().available)
        assertEquals(0L, cpu.snapshot().packNs)
        assertEquals(1L, cpu.snapshot().packCalls)
        val disabled: AvcCpuCounters? = null
        assertEquals(100L, disabled.measureCpu(AvcCpuCounters.SWAP) { ++now })
    }

    @Test fun phaseTextureReuseDoesNotCountAsAnotherUpload() {
        val cpu = AvcCpuCounters { 0L }
        cpu.recordTextures(345_600, 1, 0)
        val first = cpu.snapshot()
        cpu.recordTextures(0, 0, 2)
        val later = cpu.snapshot()
        assertEquals(345_600L, later.textureBytes)
        assertEquals(1L, later.textureUploads)
        assertEquals(2L, later.textureReuses)
        assertEquals(0L, first.textureReuses)
    }
}

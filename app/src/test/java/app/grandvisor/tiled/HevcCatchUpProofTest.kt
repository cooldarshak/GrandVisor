package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class HevcCatchUpProofTest {
    // One two-tile IDR followed by a retained sample. Only the exact
    // second bit of each IDR slice header may change on the recovery copy.
    private val source = byteArrayOf(
        0,0,0,3,40,1,0xe0.toByte(), 0,0,0,3,40,1,0x60,
        0,0,0,3,2,1,0x80.toByte(),
    )
    private val plan = intArrayOf(0,2,6,13, 4, 0,14,0,1, 14,7,1,1)

    @Test fun validatedEditsAreIsolatedFromCacheAndNormalCut() {
        val before = source.copyOf()
        val proof = HevcCatchUpProof.decodePlan(source,1,plan)
        assertEquals(2,proof.samples?.size)
        assertEquals("proof=VERIFIED normalizedIdrTiles=2",proof.reason)
        assertNotSame(source,proof.media)
        assertArrayEquals(before,source)
        assertArrayEquals(before.apply { this[6]=0xa0.toByte(); this[13]=0x20 },proof.media)
        val next = HevcCatchUpProof.decodePlan(proof.media,1,plan.copyOfRange(4,plan.size))
        assertSame(proof.media,next.media)
        assertEquals(proof.samples,next.samples)
    }

    @Test fun declinesWrongOffsetsMissingTilesOrPostRevealDrops() {
        val before = source.copyOf()
        val invalid = listOf(
            plan.copyOf().apply { this[3]=20 },
            plan.copyOf().apply { this[2]=13 },
            intArrayOf(0,1,6) + plan.copyOfRange(4,plan.size),
            plan.copyOf().apply { this[lastIndex]=0 },
            plan.copyOf().apply { this[lastIndex-1]=0 },
        )
        for (w in invalid) {
            val proof = HevcCatchUpProof.decodePlan(source,1,w)
            assertNull(proof.samples)
            assertSame(source,proof.media)
            assertArrayEquals(before,source)
        }
    }

    @Test fun conservativeFlagOverrideRequiresHiddenNonReferenceAndConsistentCounts() {
        val input = source + byteArrayOf(0,0,0,3,0,1,0x80.toByte())
        val masked = plan.copyOf().apply { this[lastIndex-1] = 2 } + intArrayOf(21,7,1,0)
        val counts = intArrayOf(0,1,0,0,1,-2)
        val accepted = HevcCatchUpProof.decodePlan(input,2,masked + counts)
        assertEquals(listOf(true,true,false),accepted.samples?.map { it.keep })
        assertEquals("proof=VERIFIED normalizedIdrTiles=2 trailN=1 trailR=1 depUnknown=0 " +
            "depYes=1 depNo=0 depReserved=0 skippedDepYes=1 skipped=1",accepted.reason)
        for (bad in listOf(
            intArrayOf(0,1,0,0,2,-2), intArrayOf(0,0,0,1,1,-2),
            intArrayOf(1,1,0,0,1,-2), intArrayOf(0,1,0,0,0,-2),
            intArrayOf(0,-1,0,0,0,-2), intArrayOf(-2),
        )) assertNull(HevcCatchUpProof.decodePlan(input,2,masked + bad).samples)
        val ref = input.copyOf().apply { this[25] = 2 }
        assertEquals("proof=JNI_DROP_REFERENCE",
            HevcCatchUpProof.decodePlan(ref,2,masked + counts).reason)
    }

    @Test fun structuralDeclineSurvivesWithoutPayload() {
        val reason = "proof=RPS_CURRENT error=Metadata sample=7 tile=-1 ptsTick=9 nal=1 value=6 expected=9"
        val failed = intArrayOf(-1) + reason.map { it.code }.toIntArray()
        val proof = HevcCatchUpProof.decodePlan(source,1,failed)
        assertNull(proof.samples)
        assertSame(source,proof.media)
        assertEquals(reason,proof.reason)
        assertEquals("proof=JNI_BAD_REASON",
            HevcCatchUpProof.decodePlan(source,1,failed+10).reason)
    }
}

package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PickerFragmentTransferTest {
    private val key = FiniteArchiveMetadataReuse.FragmentKey("https://fixture/body",0,-1,"init",0,5_760_000,1)
    private fun source(media: FiniteArchiveMetadataReuse.FragmentKey = key, network: Any = "wifi",
                       label: String = "channel-1", height: Int = 540, variant: String = "one",
                       programme: Long = 12_000L) =
        PickerFragmentTransfer.Source(media,network,label,height,variant,programme)
    private val clock = ArchiveStartupClock(1_407_125L,1f,true,true,
        listOf(1_407_360_000L,1_409_280_000L),programmeBufferMs=48_993L)

    @Test fun manualBuild29ReadsJoinAfterOldTimeoutWithoutACopyOrSecondCacheUse() {
        // Relative to foreground lane starts: 03.964 -> 04.241, 10.184 -> 10.577.
        // Advance the source clock deterministically at the subscription barrier.
        for ((height,size,wait) in listOf(Triple(540,1_164_839,277L),Triple(1080,3_942_796,393L))) {
            var now = 0L
            val owner = FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
            val scope = owner.scope("ua","auth","ticket")
            val (picker, receipt) = scope.withWarmReceipt()
            val ticket = checkNotNull(scope.fragmentTicket())
            val request = source(height=height)
            val transfer = checkNotNull(picker.beginPicker(request,ticket,1_000L))
            val reader = checkNotNull(scope.expectingReceipt(receipt).pickerTransfer(request,ticket))
            val bytes = ByteArray(size) { 7 }
            val selected = if (height == 540) clock else clock.copy(positionMs=1_412_815L,
                queuedCutsUs=listOf(1_415_040_000L),programmeBufferMs=27_566L)
            val start = if (height == 540) 1_405_440_000L else 1_411_200_000L
            try {
                val body = reader.take(5L*1024*1024) {
                    if (transfer.waiting && now == 0L) {
                        now = wait
                        assertTrue(transfer.offer(bytes,4_000L))
                        transfer.finish()
                    }
                    PickerFragmentTransfer.waitMs(selected,now,start,key.durationUs)
                }
                assertSame(bytes,checkNotNull(body).bytes)
                assertEquals(receipt.id,body.pickerId)
                assertEquals(receipt.epoch,body.epoch)
                assertNull(reader.take(5L*1024*1024) { 500L })
                assertNull(scope.expectingReceipt(receipt).fragment(key,networkScope="wifi"))
                assertEquals(1,receipt.preparedFragments())
                assertEquals(1,receipt.consumedFragments())
                assertEquals(0,receipt.residentFragments("wifi"))
                receipt.retireReads()
                assertEquals(7,bytes.first().toInt())
            } finally { bytes.fill(0); owner.clear() }
        }
    }

    @Test fun aSupersededCutCanPassAnUnfinishedTransferToItsExactSuccessor() {
        val owner = FiniteArchiveMetadataReuse { 0L }
        val scope = owner.scope("ua","auth","ticket")
        val (picker,receipt) = scope.withWarmReceipt()
        val ticket = checkNotNull(scope.fragmentTicket())
        val transfer = checkNotNull(picker.beginPicker(source(),ticket,1_000L))
        val bytes = byteArrayOf(1,2,3)
        try {
            assertNull(transfer.take(2L) { if (transfer.waiting) 0L else 500L })
            assertFalse(transfer.waiting)
            val successor = checkNotNull(scope.expectingReceipt(receipt).pickerTransfer(source(), ticket))
            var offered = false
            val result = successor.take(8L) {
                if (transfer.waiting && !offered) {
                    assertNull(transfer.take(8L) { 500L })
                    offered = transfer.offer(bytes,800L)
                    assertTrue(offered)
                }
                500L
            }
            assertSame(bytes, checkNotNull(result).bytes)
            assertNull(transfer.take(8L) { 500L })
            assertEquals(1,receipt.consumedFragments())
        } finally { owner.clear() }
    }

    @Test fun overlappingCompanionsRemainIndependentlyAddressableUntilRetirement() {
        val owner = FiniteArchiveMetadataReuse { 0L }
        val scope = owner.scope("ua","auth","ticket")
        val (picker,receipt) = scope.withWarmReceipt()
        val ticket = checkNotNull(scope.fragmentTicket())
        val reader = scope.expectingReceipt(receipt)
        val other = source(key.copy(uri = "second"), label = "channel-2")
        val first = checkNotNull(picker.beginPicker(source(),ticket,1_000L))
        val second = checkNotNull(picker.beginPicker(other,ticket,1_000L))
        try {
            assertSame(first,reader.pickerTransfer(source(),ticket))
            assertSame(second,reader.pickerTransfer(other,ticket))
            assertNull(picker.beginPicker(source(),ticket,1_000L))
            val body = byteArrayOf(1,2,3)
            assertNull(first.take(8L) {
                if (first.waiting && body[0].toInt() != 0) {
                    assertTrue(first.offer(body,800L))
                    receipt.retireReads()
                }
                500L
            })
            assertArrayEquals(ByteArray(3),body)
            assertNull(reader.pickerTransfer(other,ticket))
            assertNull(second.take(8L) { 500L })
        } finally { owner.clear() }
    }

    @Test fun onlyExactMediaOwnerRenditionClockAndNetworkCanSubscribe() {
        val owner = FiniteArchiveMetadataReuse { 0L }
        val scope = owner.scope("ua","auth","ticket")
        val (picker,receipt) = scope.withWarmReceipt()
        val ticket = checkNotNull(scope.fragmentTicket())
        val foreground = scope.expectingReceipt(receipt)
        val read = checkNotNull(picker.beginPicker(source(),ticket,1_000L))
        try {
            assertNull(scope.pickerTransfer(source(),ticket))
            assertNull(scope.expectingReceipt(scope.withWarmReceipt().second).pickerTransfer(source(),ticket))
            assertNull(foreground.pickerTransfer(source(),ticket+1))
            for (other in listOf(source(network="cell"),source(label="channel-2"),source(height=1080),
                source(variant="two"),source(programme=13_000L),source(key.copy(uri="different")),
                source(key.copy(offset=1)),source(key.copy(length=4)),source(key.copy(initDigest="different")),
                source(key.copy(startUs=2)),source(key.copy(durationUs=3)),source(key.copy(discontinuity=2))))
                assertNull(foreground.pickerTransfer(other,ticket))
            assertSame(read,foreground.pickerTransfer(source(),ticket))
            owner.scope("ua","auth","replacement")
            assertNull(foreground.pickerTransfer(source(),ticket))
            assertNull(read.take(8L) { 500L })
        } finally { owner.clear() }
    }

    @Test fun queuedDeliveryIsWipedOnRetirementExpiryOrPressureBeforeTake() {
        for (failure in 0..4) {
            var now=0L
            val owner=FiniteArchiveMetadataReuse { now }
            val scope=owner.scope("ua","auth","ticket")
            val (picker,receipt)=scope.withWarmReceipt()
            val transfer=checkNotNull(picker.beginPicker(source(),scope.fragmentTicket()!!,900L))
            val bytes=byteArrayOf(1,2,3)
            try {
                val taken=transfer.take(8L) {
                    if (transfer.waiting && now == 0L) {
                        assertTrue(transfer.offer(bytes,800L))
                        now = 1L
                        when (failure) {
                            0 -> receipt.retireReads()
                            1 -> owner.clear()
                            2 -> owner.constrainMedia(true)
                            3 -> now=800L
                            4 -> scope.trimFragments()
                        }
                    }
                    500L
                }
                assertNull(taken)
                assertArrayEquals(ByteArray(bytes.size),bytes)
                assertEquals(0,receipt.consumedFragments())
            } finally { owner.clear() }
        }
    }

    @Test fun rejectedDeliveryKeepsProducerOwnershipAndUnblocksForegroundFallback() {
        for (failure in 0..3) {
            var now = 0L
            val owner = FiniteArchiveMetadataReuse { now }
            val scope = owner.scope("ua","auth","ticket")
            val (picker,receipt) = scope.withWarmReceipt()
            val transfer = checkNotNull(picker.beginPicker(source(),scope.fragmentTicket()!!,900L))
            val bytes = byteArrayOf(1,2,3)
            try {
                assertNull(transfer.take(if (failure==0) 2L else 8L) {
                    if (transfer.waiting && now == 0L) {
                        now = if (failure==1) 900L else 1L
                        if (failure==2) transfer.retire()
                        assertFalse(transfer.offer(bytes,if (failure==3) 1L else 2_000L))
                        transfer.finish()
                    }
                    500L
                })
                assertEquals(1,bytes.first().toInt())
                assertEquals(0,receipt.consumedFragments())
                assertFalse(transfer.waiting)
            } finally { owner.clear() }
        }
    }

    @Test fun progressingFlightSpendsOnlyTheRetryAllowance() {
        fun remaining(c: ArchiveStartupClock, age: Long = 0) =
            PickerFragmentTransfer.waitMs(c, age, 1_405_440_000L, key.durationUs, completing = true)
        assertEquals(1_625L, remaining(clock))
        assertEquals(120L, remaining(clock.copy(programmeBufferMs = 6_220), 100L))
        assertEquals(0L, remaining(clock.copy(programmeBufferMs = 6_220), 220L))
        assertEquals(0L, remaining(clock.copy(rendererReadUs = 1_409_250_000L)))
        assertEquals(0L, remaining(clock.copy(advancing = false)))
        assertEquals(0L, remaining(clock.copy(queuedCutsUs = emptyList())))
        assertEquals(0L, remaining(clock, 1_625L))
    }

    @Test fun deadlineHonoursRendererReserveQueueLeadAndBoundedFallback() {
        fun wait(c: ArchiveStartupClock, age: Long=0L) =
            PickerFragmentTransfer.waitMs(c,age,1_405_440_000L,5_760_000L)
        assertEquals(1_200L,wait(clock))
        assertEquals(0L,wait(clock.copy(queuedCutsUs=emptyList())))
        assertEquals(0L,wait(clock.copy(rendererReadUs=1_409_250_000L)))
        assertEquals(0L,wait(clock.copy(advancing=false)))
        assertEquals(0L,wait(clock.copy(upcomingCameraChange=false)))
        assertEquals(0L,wait(clock.copy(programmeBufferMs=null)))
        assertEquals(0L,wait(clock.copy(programmeBufferMs=5_999L)))
        assertEquals(120L,wait(clock.copy(programmeBufferMs=6_220L),100L))
        assertEquals(0L,wait(clock.copy(programmeBufferMs=8_000L,speed=2f)))
        assertEquals(805L,wait(clock.copy(recentReadMs=1_000L)))
        assertEquals(0L,wait(clock,1_305L))
    }
}

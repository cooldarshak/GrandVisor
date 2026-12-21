package app.grandvisor.cast

import app.grandvisor.scene.BakedAvcAccessUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BakedCastCodecFramingTest {
    @Test fun joinedAudioReadsBothExtentsWithoutMaterializingTheWholeStream() {
        val init = byteArrayOf(1,2,3)
        val media = byteArrayOf(4,5,6,7)
        val joined = init + media
        for (position in -1L..8L) for (requested in 0..8) {
            val target = ByteArray(12) { 99 }
            val expected = if (position < 0 || position >= joined.size) -1
                else minOf(requested, joined.size-position.toInt())
            assertEquals(expected,readJoinedAudio(init,media,position,target,2,requested))
            if (expected >= 0) {
                assertArrayEquals(joined.copyOfRange(position.toInt(),position.toInt()+expected),
                    target.copyOfRange(2,2+expected))
            }
            assertEquals(99,target[0].toInt())
            assertEquals(99,target[11].toInt())
        }
        val source=java.nio.ByteBuffer.wrap(media)
        assertArrayEquals(BakedAacAdts.wrap(media,48_000,2),
            BakedAacAdts.wrap(source,media.size,48_000,2,false) { assertEquals(false,it) })
    }

    @Test fun avccAccessUnitsBecomeAnnexBWithoutLosingTheNalUnits() {
        val avcc = byteArrayOf(0, 0, 0, 2, 0x65, 0x12, 0, 0, 0, 3, 0x41, 0x34, 0x56)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x12, 0, 0, 0, 1, 0x41, 0x34, 0x56),
            BakedAvcAccessUnit.annexB(avcc))
    }

    @Test fun lengthPrefixWithAnImpossibleAnnexHeaderIsConverted() {
        for (low in listOf(0, 128, 255)) {
            val payload = byteArrayOf(0x65) + ByteArray(255 + low) { 0x55 }
            val framed = byteArrayOf(0, 0, 1, low.toByte()) + payload
            assertArrayEquals(byteArrayOf(0, 0, 0, 1) + payload, BakedAvcAccessUnit.annexB(framed))
        }
    }

    @Test fun ambiguous357ByteUnitUsesOnlyThisEncodersPictureFraming() {
        val payload = byteArrayOf(0x41) + ByteArray(356) { 0x55 }
        val ambiguous = byteArrayOf(0, 0, 1, 0x65) + payload
        val expected = byteArrayOf(0, 0, 0, 1) + payload
        val avcc = BakedAvcAccessUnit.Framing()
        val annex = BakedAvcAccessUnit.Framing()
        fun copy(bytes: ByteArray, framing: BakedAvcAccessUnit.Framing): ByteArray {
            val input = java.nio.ByteBuffer.allocateDirect(bytes.size + 3).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            input.position(3)
            input.put(bytes)
            val output = BakedAvcAccessUnit.copyAnnexB(input, 3, bytes.size, byteArrayOf(), false, framing)
            assertEquals(input.capacity(), input.position())
            return output
        }
        assertThrows(IllegalArgumentException::class.java) { copy(ambiguous, avcc) }
        copy(byteArrayOf(0, 0, 0, 2, 0x65, 0x12), avcc)
        copy(byteArrayOf(0, 0, 0, 1, 0x65, 0x12), annex)
        assertArrayEquals(expected, copy(ambiguous, avcc))
        assertArrayEquals(ambiguous, copy(ambiguous, annex))
        assertThrows(IllegalArgumentException::class.java) { BakedAvcAccessUnit.annexB(ambiguous) }
        byteArrayOf(0, 0, 1, 0x41).copyInto(ambiguous, 90)
        assertArrayEquals(ambiguous, BakedAvcAccessUnit.annexB(ambiguous))
    }

    @Test fun pendingFirstPictureIsOwnedAndEmittedBeforeTheFramingEvidence() {
        for (annex in listOf(false, true)) {
            val payload = byteArrayOf(0x41) + ByteArray(356) { 0x55 }
            val prefix = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
            val ambiguous = byteArrayOf(0, 0, 1, 0x65) + payload
            val expected = if (annex) ambiguous else byteArrayOf(0, 0, 0, 1) + payload
            val source = java.nio.ByteBuffer.wrap(byteArrayOf(99) + ambiguous)
            val rows = mutableListOf<Triple<Long, Boolean, ByteArray>>()
            BakedAvcAccessUnit.Pictures { time, key, bytes -> rows.add(Triple(time, key, bytes)) }.use { pictures ->
                pictures.submit(source, 1, ambiguous.size, prefix, 17L, true, false) {}
                assertEquals(0, rows.size)
                source.array().fill(0) // codec slot has already been released
                val next = byteArrayOf(0, 0, 0, if (annex) 1 else 2, 0x41, 0x34)
                pictures.submit(java.nio.ByteBuffer.wrap(next), 0, next.size, byteArrayOf(), 23L, false, false) {}
                assertEquals(listOf(17L to true, 23L to false), rows.map { it.first to it.second })
                assertArrayEquals(prefix + expected, rows[0].third)
                assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x41, 0x34), rows[1].third)
                pictures.formatChanged()
                pictures.submit(java.nio.ByteBuffer.wrap(ambiguous), 0, ambiguous.size, prefix, 50L, true, false) {}
                assertThrows(IllegalStateException::class.java) { pictures.formatChanged() }
                assertThrows(IllegalArgumentException::class.java) {
                    pictures.submit(java.nio.ByteBuffer.wrap(ambiguous), 0, ambiguous.size, prefix, 60L, false, false) {}
                }
                assertEquals(2, rows.size)
            }
        }
    }

    @Test fun pendingFirstPictureHasAFixedByteCapAndRejectsInvalidInput() {
        val first = byteArrayOf(0, 0, 1, 0x65, 0x41) + ByteArray(356) { 0x55 }
        val tooLarge = first + byteArrayOf(0, 2, 0, 0, 0x41) + ByteArray(131071) { 0x55 }
        for (data in listOf(tooLarge, byteArrayOf(0, 0, 0, 7, 0x41))) {
            BakedAvcAccessUnit.Pictures { _, _, _ -> error("Unexpected output") }.use { pictures ->
                assertThrows(IllegalArgumentException::class.java) {
                    pictures.submit(java.nio.ByteBuffer.wrap(data), 0, data.size, byteArrayOf(), 0L, true, false) {}
                }
            }
        }
    }

    @Test fun existingAnnexBHeadersRemainUnchanged() {
        val annex = byteArrayOf(0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68, 0x23)
        assertArrayEquals(annex, BakedAvcAccessUnit.annexB(annex))
        assertThrows(IllegalArgumentException::class.java) {
            BakedAvcAccessUnit.annexB(byteArrayOf(0, 0, 0, 8, 0x65))
        }
    }

    @Test fun adtsWrapsOriginalStereo48kAacAndKeepsExactFrameSize() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val adts = BakedAacAdts.wrap(payload, 48_000, 2)
        assertEquals(12, adts.size)
        assertEquals(0xff, adts[0].toInt() and 255)
        assertEquals(0xf1, adts[1].toInt() and 255)
        assertEquals(3, (adts[2].toInt() ushr 2) and 15) // 48 kHz index
        assertEquals(2, ((adts[2].toInt() and 1) shl 2) or ((adts[3].toInt() ushr 6) and 3))
        val declaredSize = ((adts[3].toInt() and 3) shl 11) or
            ((adts[4].toInt() and 255) shl 3) or ((adts[5].toInt() ushr 5) and 7)
        assertEquals(adts.size, declaredSize)
        assertArrayEquals(payload, adts.copyOfRange(7, adts.size))
    }

    @Test fun adtsRejectsUnsupportedAacRates() {
        assertThrows(IllegalArgumentException::class.java) { BakedAacAdts.wrap(byteArrayOf(1), 12_345, 2) }
    }
}

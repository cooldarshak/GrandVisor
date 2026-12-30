package app.grandvisor.cast

import app.grandvisor.Settings
import app.grandvisor.cast.local.TimingMessageChunks
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CastTimingSeekGenerationTest {
    private val playback = "seek-generation-test"

    private fun table(id: Long, epoch: Long?, driver: String = "1", rank: Int = 1): JSONObject {
        val row = JSONArray().put(driver).put(rank).put(false).put(false)
            .put(JSONObject.NULL).put(JSONObject.NULL).put(JSONObject.NULL)
            .put(JSONArray().put(JSONObject.NULL).put(JSONObject.NULL).put(JSONObject.NULL))
            .put(JSONObject.NULL).put(JSONObject.NULL).put(JSONObject.NULL)
            .put(JSONObject.NULL).put(0).put(JSONObject.NULL).put(JSONObject.NULL)
        return JSONObject().put("version", 1).put("kind", "table")
            .put("playbackId", playback).put("id", id)
            .put("rows", JSONArray().put(row)).put("stoppedDrivers", JSONArray())
            .apply { if (epoch != null) put("clockEpoch", epoch) }
    }

    private fun frame(sequence: Long, id: Long, epoch: Long?, position: Long): JSONObject =
        JSONObject("""{
            "version":1,"kind":"frame","geometry":"","utc":1000,
            "density":1,"fontScale":1,"mapMode":"OFF","map":null,"tower":null,
            "rotation":0,"mapOpacity":1,"dot":3,"label":8,
            "towerOpacity":1,"towerFont":1,"towerHeader":0,
            "tv":true,"onTop":null,"leader":null,"cars":[],
            "condition":0,"yellow":[],"resumption":null,"stop":null,"circle":null,
            "header":["Race","", -1, "", []],"message":null
        }""").put("playbackId", playback).put("sequence", sequence)
            .put("tableId", id).put("position", position).put("speedUnit", Settings.KMH)
            .apply { if (epoch != null) put("clockEpoch", epoch) }

    @Test fun lateTableCannotRestoreOldRanksAndMotionCanContinueBeforeFreshTable() = runBlocking {
        var time = 1000L
        val receiver = CastTimingReceiver { time }
        receiver.acceptAsync(table(10, 0), playback)
        receiver.acceptAsync(frame(1, 10, 0, 1000), playback)
        assertEquals("1", receiver.currentTable!!.rows.single().first)
        receiver.onSeek(1000, 50000)
        assertNull(receiver.frame)
        assertNull(receiver.currentTable)
        assertEquals(-1L, receiver.health().lastTableAgeMs)

        time += 200
        receiver.acceptAsync(table(11, 0, "44"), playback)
        receiver.acceptAsync(frame(2, 10, 0, 1200), playback)
        assertNull(receiver.currentTable)
        assertNull(receiver.frame)
        assertEquals(1L, receiver.health().tablesAccepted)

        receiver.acceptAsync(frame(3, 11, 1, 50000), playback)
        assertEquals(50000L, receiver.frame!!.positionMs)
        assertTrue(receiver.frame!!.table.rows.isEmpty())
        assertNull(receiver.currentTable)
        receiver.acceptAsync(table(11, 1, "63", 2), playback)
        assertEquals("63", receiver.currentTable!!.rows.single().first)
        receiver.acceptAsync(table(12, 0, "44"), playback)
        assertEquals("63", receiver.currentTable!!.rows.single().first)
        receiver.acceptAsync(frame(4, 11, 1, 50200), playback)
        assertEquals("63", receiver.frame!!.table.rows.single().first)

        receiver.onSeek(50200, 2000)
        receiver.acceptAsync(table(11, 2, "63", 2), playback) // unchanged row version, new epoch
        receiver.acceptAsync(frame(5, 11, 2, 2000), playback)
        assertEquals(2L, receiver.clockEpoch)
        assertEquals("63", receiver.frame!!.table.rows.single().first)
        assertEquals(3L, receiver.health().tablesAccepted)
        receiver.clear()
        assertNull(receiver.currentTable)
        assertNull(receiver.frame)
    }

    @Test fun firstFrameCannotInheritTableFromDifferentEpochAndLegacyStillConnects() {
        val receiver = CastTimingReceiver { 1000L }
        receiver.accept(table(3, 4, "44"), playback)
        receiver.accept(frame(1, 3, 5, 1000), playback)
        assertEquals(5L, receiver.clockEpoch)
        assertNull(receiver.currentTable)
        assertTrue(receiver.frame!!.table.rows.isEmpty())
        receiver.accept(table(3, 5, "63"), playback)
        assertEquals("63", receiver.currentTable!!.rows.single().first)
        receiver.accept(table(4, null, "44"), playback)
        assertEquals("63", receiver.currentTable!!.rows.single().first)

        receiver.clear()
        receiver.accept(table(3, null, "44"), playback)
        receiver.accept(frame(1, 3, null, 1000), playback)
        assertEquals("44", receiver.frame!!.table.rows.single().first)
        receiver.onSeek(1000, 50000)
        receiver.accept(frame(2, 3, null, 1200), playback)
        assertNull(receiver.frame)
        receiver.accept(frame(3, 3, null, 50000), playback)
        assertEquals("44", receiver.frame!!.table.rows.single().first)
    }

    @Test fun restoringAnIncumbentLoadKeepsItsClockEpochWithoutReusingItsOldTimingPackets() {
        val receiver = CastTimingReceiver { 1000L }
        receiver.accept(table(7, 5, "44"), playback)
        receiver.accept(frame(12, 7, 5, 1200), playback)
        receiver.restorePlaybackEpoch(5L)
        assertEquals(5L, receiver.clockEpoch)
        assertNull(receiver.currentTable)
        assertNull(receiver.frame)
        receiver.accept(table(8, 4, "44"), playback)
        assertNull(receiver.currentTable)
        receiver.accept(table(7, 5, "63"), playback)
        receiver.accept(frame(1, 7, 5, 1200), playback)
        assertEquals("63", receiver.frame!!.table.rows.single().first)
    }

    @Test fun seekDiscardsChunkAlreadyParsingWithoutBlockingTheReceiverOwner() = runBlocking {
        val decoding = CompletableDeferred<Unit>()
        val allowDecode = CountDownLatch(1)
        val waitForSeek = AtomicBoolean(false)
        val receiver = CastTimingReceiver {
            if (waitForSeek.getAndSet(false)) {
                decoding.complete(Unit)
                check(allowDecode.await(5, TimeUnit.SECONDS))
            }
            1000L
        }
        receiver.acceptAsync(table(3, 0, "44"), playback)
        receiver.acceptAsync(frame(1, 3, 0, 1000), playback)
        // A matching wire epoch by itself cannot qualify work started before the seek.
        val packets = TimingMessageChunks.split(table(4, 1, "16").put("padding", "a".repeat(32_000)))
        assertTrue(packets.size > 1)
        for (packet in packets.dropLast(1)) receiver.acceptAsync(packet, playback)
        waitForSeek.set(true)
        val retired = launch { receiver.acceptAsync(packets.last(), playback) }
        try {
            withTimeout(4_000) { decoding.await() }
            receiver.onSeek(1000, 50000)
        } finally {
            allowDecode.countDown()
        }
        retired.join()
        assertEquals(1L, receiver.health().tablesAccepted)
        assertNull(receiver.currentTable)

        val current = TimingMessageChunks.split(table(4, 1, "63").put("padding", "a".repeat(32_000)))
        for (packet in current) receiver.acceptAsync(packet, playback)
        receiver.acceptAsync(frame(2, 4, 1, 50000), playback)
        assertEquals("63", receiver.frame!!.table.rows.single().first)
        assertEquals(50000L, receiver.frame!!.positionMs)
    }

    @Test fun seekBetweenLocalPacketsRetiresEntirePublication() = runBlocking {
        val receiver = CastTimingReceiver { 1000L }
        val packets = object : AbstractList<JSONObject>() {
            override val size = 2
            override fun get(index: Int): JSONObject {
                if (index == 1) receiver.onSeek(1000, 50000)
                return table(index + 1L, index.toLong())
            }
        }
        receiver.acceptLocal(CastTimingPublisher.LocalBatch(packets), playback)
        assertNull(receiver.currentTable)
        assertEquals(1L, receiver.health().tablesAccepted)
        receiver.acceptLocal(CastTimingPublisher.LocalBatch(listOf(table(2, 1))), playback)
        assertEquals(2L, receiver.health().tablesAccepted)
    }

    @Test fun optionalTimingDoesNotBlockControlAndSeekRetiresQueuedWork() = runBlocking {
        val release = CountDownLatch(1)
        val parsing = CompletableDeferred<Unit>()
        val receiver = CastTimingReceiver {
            parsing.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            1000L
        }
        val errors = mutableListOf<Exception>()
        val first = TimingMessageChunks.split(table(1, 0).put("padding", "a".repeat(32_000))).first()
        try {
            assertTrue(receiver.enqueueTiming(this, first, playback) { errors.add(it) })
            withTimeout(4_000) { parsing.await() }
            repeat(24) {
                assertTrue(receiver.enqueueTiming(this, table(2, 1, "44"), playback) { errors.add(it) })
            }
            assertFalse(receiver.enqueueTiming(this, table(3, 1), playback) { errors.add(it) })
            receiver.onSeek(1000, 50000)
        } finally {
            release.countDown()
        }
        assertTrue(receiver.enqueueTiming(this, JSONObject().put("kind","chunk"), playback) { errors.add(it) })
        assertTrue(receiver.enqueueTiming(this, table(2, 1, "63"), playback) { errors.add(it) })
        assertTrue(receiver.enqueueTiming(this, frame(2, 2, 1, 50000), playback) { errors.add(it) })
        withTimeout(4_000) {
            while (receiver.frame == null) kotlinx.coroutines.yield()
        }
        assertEquals(1, errors.size)
        assertEquals(1L, receiver.health().tablesAccepted)
        assertEquals("63", receiver.frame!!.table.rows.single().first)
    }

    @Test fun invalidStandaloneMessageRetiresAnyInterruptedChunk() {
        val assembler = TimingMessageChunks.Assembler { 1000L }
        val parts = TimingMessageChunks.split(table(1, 0).put("padding", "a".repeat(31_000)))
        assertEquals(2, parts.size)
        assertNull(assembler.accept(parts.first()))
        assertThrows(IllegalArgumentException::class.java) {
            assembler.accept(table(2, 0).put("padding", "b".repeat(31_000)))
        }
        assertThrows(IllegalArgumentException::class.java) { assembler.accept(parts.last()) }
        assertNull(assembler.accept(parts.first()))
        assertEquals(1L, assembler.accept(parts.last())!!.getLong("id"))
    }

    @Test fun invalidInitialFrameCannotCommitClockEpoch() {
        val receiver = CastTimingReceiver { 1000L }
        receiver.accept(table(3, 4), playback)
        assertThrows(IllegalArgumentException::class.java) {
            receiver.accept(frame(1, 3, 5, -1), playback)
        }
        assertEquals(0L, receiver.clockEpoch)
        assertEquals(0L, receiver.health().framesAccepted)
        assertNull(receiver.frame)
        receiver.accept(frame(1, 3, 4, 1000), playback)
        assertEquals(4L, receiver.clockEpoch)
        assertEquals("1", receiver.frame!!.table.rows.single().first)
    }
}

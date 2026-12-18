package app.grandvisor.cast

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.grandvisor.tiled.CmafHttpReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CastSidecarMetadataLifecycleTest {
    private val dash="""<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT10S" minBufferTime="PT1S"><Period duration="PT10S"><AdaptationSet mimeType="audio/mp4"><Representation id="a" bandwidth="64000"><BaseURL>audio.mp4</BaseURL></Representation></AdaptationSet></Period></MPD>""".toByteArray()

    @Test fun concurrentFreshClearMetadataSharesOneAuthorizedRead() = exerciseConcurrent("max-age=60",1)
    @Test fun noStoreNeverSharesOrRetainsParsedMetadata() = exerciseConcurrent("no-store",2)

    private fun exerciseConcurrent(cacheControl:String,expectedReads:Int) {
        val opened=CountDownLatch(1);val release=CountDownLatch(1)
        val secondStarted=CountDownLatch(1);val reads=java.util.concurrent.atomic.AtomicInteger()
        val factory=DataSource.Factory { object:DataSource {
            private val delegate=ByteArrayDataSource(dash)
            override fun addTransferListener(listener:TransferListener) {}
            override fun open(spec:DataSpec):Long {
                val size=delegate.open(spec)
                if(reads.incrementAndGet()==1){opened.countDown();check(release.await(5,TimeUnit.SECONDS))}
                return size
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int)=delegate.read(buffer,offset,length)
            override fun getUri():Uri?=delegate.uri
            override fun getResponseHeaders()=mapOf("Cache-Control" to listOf(cacheControl))
            override fun close()=delegate.close()
        } }
        val metadata=CastSidecarMetadata(CmafHttpReader(factory),{true})
        val pool=Executors.newFixedThreadPool(2)
        val uri=Uri.parse("https://example.invalid/manifest.mpd")
        try {
            val first=pool.submit<CastSidecarMetadata.Parsed?> { metadata.load(uri,true) }
            assertTrue(opened.await(5,TimeUnit.SECONDS))
            val second=pool.submit<CastSidecarMetadata.Parsed?> { secondStarted.countDown();metadata.load(uri,true) }
            assertTrue(secondStarted.await(5,TimeUnit.SECONDS))
            release.countDown()
            val a=first.get(5,TimeUnit.SECONDS);val b=second.get(5,TimeUnit.SECONDS)
            assertTrue(a is CastSidecarMetadata.Parsed.Dash);assertTrue(b is CastSidecarMetadata.Parsed.Dash)
            assertEquals(expectedReads,reads.get())
            if(expectedReads==1)assertSame(a,b) else assertNotSame(a,b)
        } finally { release.countDown();metadata.close();pool.shutdownNow() }
    }

    @Test fun noStoreReleasesAllWaitersToIndependentReads() {
        val leaderOpened=CountDownLatch(1);val releaseLeader=CountDownLatch(1)
        val followersOpened=CountDownLatch(3);val releaseFollowers=CountDownLatch(1)
        val reads=java.util.concurrent.atomic.AtomicInteger()
        val factory=DataSource.Factory { object:DataSource {
            private val delegate=ByteArrayDataSource(dash)
            override fun addTransferListener(listener:TransferListener) {}
            override fun open(spec:DataSpec):Long {
                val size=delegate.open(spec)
                if(reads.incrementAndGet()==1) { leaderOpened.countDown();check(releaseLeader.await(5,TimeUnit.SECONDS)) }
                else { followersOpened.countDown();check(releaseFollowers.await(5,TimeUnit.SECONDS)) }
                return size
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int)=delegate.read(buffer,offset,length)
            override fun getUri():Uri?=delegate.uri
            override fun getResponseHeaders()=mapOf("Cache-Control" to listOf("no-store"))
            override fun close()=delegate.close()
        } }
        val metadata=CastSidecarMetadata(CmafHttpReader(factory),{true})
        val pool=Executors.newFixedThreadPool(4)
        val threads=java.util.concurrent.CopyOnWriteArrayList<Thread>()
        val started=CountDownLatch(3)
        val uri=Uri.parse("https://example.invalid/manifest.mpd")
        try {
            val leader=pool.submit<CastSidecarMetadata.Parsed?> { metadata.load(uri,true) }
            assertTrue(leaderOpened.await(5,TimeUnit.SECONDS))
            val followers=(0 until 3).map { pool.submit<CastSidecarMetadata.Parsed?> {
                threads.add(Thread.currentThread());started.countDown();metadata.load(uri,true)
            } }
            assertTrue(started.await(5,TimeUnit.SECONDS))
            val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while(threads.any { it.state != Thread.State.TIMED_WAITING } && System.nanoTime()<deadline) Thread.yield()
            assertTrue(threads.all { it.state == Thread.State.TIMED_WAITING })
            releaseLeader.countDown()
            assertTrue(followersOpened.await(5,TimeUnit.SECONDS))
            releaseFollowers.countDown()
            assertNotNull(leader.get(5,TimeUnit.SECONDS))
            followers.forEach { assertNotNull(it.get(5,TimeUnit.SECONDS)) }
            assertEquals(4,reads.get())
        } finally { releaseLeader.countDown();releaseFollowers.countDown();metadata.close();pool.shutdownNow() }
    }

    @Test fun stalledLeaderDoesNotHoldMandatoryFollowerIndefinitely() {
        val leaderOpened=CountDownLatch(1);val releaseLeader=CountDownLatch(1)
        val opens=java.util.concurrent.atomic.AtomicInteger()
        val factory=DataSource.Factory { object:DataSource {
            private val delegate=ByteArrayDataSource(dash)
            override fun addTransferListener(listener:TransferListener) {}
            override fun open(spec:DataSpec):Long {
                val size=delegate.open(spec)
                if(opens.incrementAndGet()==1){leaderOpened.countDown();check(releaseLeader.await(5,TimeUnit.SECONDS))}
                return size
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int)=delegate.read(buffer,offset,length)
            override fun getUri():Uri?=delegate.uri
            override fun getResponseHeaders()=mapOf("Cache-Control" to listOf("no-store"))
            override fun close()=delegate.close()
        } }
        val metadata=CastSidecarMetadata(CmafHttpReader(factory),{true})
        val pool=Executors.newFixedThreadPool(2)
        val uri=Uri.parse("https://example.invalid/manifest.mpd")
        try {
            val leader=pool.submit<CastSidecarMetadata.Parsed?> { metadata.load(uri,true) }
            assertTrue(leaderOpened.await(5,TimeUnit.SECONDS))
            val follower=pool.submit<CastSidecarMetadata.Parsed?> { metadata.load(uri,true) }
            assertNotNull(follower.get(2,TimeUnit.SECONDS))
            assertFalse(leader.isDone)
            assertEquals(2,opens.get())
            releaseLeader.countDown()
            assertNotNull(leader.get(5,TimeUnit.SECONDS))
        } finally {releaseLeader.countDown();metadata.close();pool.shutdownNow()}
    }

    @Test fun cancellingWaiterDoesNotCancelLeaderOrPoisonCache() {
        val opened=CountDownLatch(1);val release=CountDownLatch(1);val waiting=CountDownLatch(1)
        val waiter=java.util.concurrent.atomic.AtomicReference<Thread>()
        val reads=java.util.concurrent.atomic.AtomicInteger()
        val factory=DataSource.Factory { object:DataSource {
            private val delegate=ByteArrayDataSource(dash)
            override fun addTransferListener(listener:TransferListener) {}
            override fun open(spec:DataSpec):Long {
                val size=delegate.open(spec);reads.incrementAndGet();opened.countDown()
                check(release.await(5,TimeUnit.SECONDS));return size
            }
            override fun read(buffer:ByteArray,offset:Int,length:Int)=delegate.read(buffer,offset,length)
            override fun getUri():Uri?=delegate.uri
            override fun getResponseHeaders()=mapOf("Cache-Control" to listOf("max-age=60"))
            override fun close()=delegate.close()
        } }
        val metadata=CastSidecarMetadata(CmafHttpReader(factory),{true})
        val pool=Executors.newFixedThreadPool(2)
        val uri=Uri.parse("https://example.invalid/manifest.mpd")
        try {
            val first=pool.submit<CastSidecarMetadata.Parsed?> { metadata.load(uri,true) }
            assertTrue(opened.await(5,TimeUnit.SECONDS))
            val interrupted=pool.submit<Throwable?> {
                waiter.set(Thread.currentThread());waiting.countDown()
                runCatching { metadata.load(uri,true) }.exceptionOrNull()
            }
            assertTrue(waiting.await(5,TimeUnit.SECONDS));waiter.get().interrupt()
            assertTrue(interrupted.get(5,TimeUnit.SECONDS) is InterruptedException)
            release.countDown()
            val a=first.get(5,TimeUnit.SECONDS)
            assertSame(a,metadata.load(uri,true));assertEquals(1,reads.get())
        } finally {release.countDown();metadata.close();pool.shutdownNow()}
    }

    @Test fun retiredOwnerRejectsReadThatFinishesLate() {
        val opened=CountDownLatch(1)
        val release=CountDownLatch(1)
        val body="#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nsegment.ts\n#EXT-X-ENDLIST\n".toByteArray()
        val factory=DataSource.Factory {
            object:DataSource {
                private val delegate=ByteArrayDataSource(body)
                override fun addTransferListener(listener:TransferListener) {}
                override fun open(spec:DataSpec):Long {
                    val result=delegate.open(spec)
                    opened.countDown()
                    check(release.await(5,TimeUnit.SECONDS))
                    return result
                }
                override fun read(buffer:ByteArray,offset:Int,length:Int)=delegate.read(buffer,offset,length)
                override fun getUri():Uri?=delegate.uri
                override fun getResponseHeaders():Map<String,List<String>> = emptyMap()
                override fun close()=delegate.close()
            }
        }
        val metadata=CastSidecarMetadata(CmafHttpReader(factory))
        val pool=Executors.newSingleThreadExecutor()
        try {
            val result=pool.submit<Throwable?> { runCatching { metadata.load(Uri.parse("https://example.invalid/a.m3u8"),true) }.exceptionOrNull() }
            assertTrue(opened.await(5,TimeUnit.SECONDS))
            metadata.close()
            release.countDown()
            assertTrue(result.get(5,TimeUnit.SECONDS) is IllegalStateException)
        } finally { release.countDown();metadata.close();pool.shutdownNow() }
    }
}

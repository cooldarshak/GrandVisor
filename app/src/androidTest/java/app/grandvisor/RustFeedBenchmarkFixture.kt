package app.grandvisor

import android.app.Instrumentation
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.upstream.DefaultAllocator
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import app.grandvisor.tiled.CmafBoxInspector
import app.grandvisor.tiled.CmafHttpReader
import app.grandvisor.tiled.HevcArchiveVodSession
import app.grandvisor.tiled.NativeStitchingSelection
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Distinct motion-constrained, clear HEVC camera inputs. The short encoded
 * source is expanded into independent random-access CMAF groups by changing
 * only tfdt/mfhd. Production archive fetch, Rust compose, validation, native
 * leases and Media3 delivery all execute on the device during playback.
 * One source uses the existing no-stitch pass-through, never a second player.
 */
@OptIn(UnstableApi::class)
internal class RustFeedBenchmarkFixture private constructor(
    private val root:File, val archive:HevcArchiveVodSession, val fixtureSha:String,
    private val feeds:Int, private val fps:Int, private val directFixture:Boolean = false
):AutoCloseable {
    private var player:ExoPlayer?=null
    private var allocator:DefaultAllocator?=null
    private var created=false

    /** Exact local, synthetic HLS offers for the ordinary direct-handoff path. */
    fun directFixtureSources():Map<String,PlayInfo> {
        check(directFixture)
        return (0 until feeds).associate { index ->
            val label="camera-$index"
            val playlist=File(root,"feed-$index/fixture.m3u8").also { check(it.isFile) }
            label to PlayInfo(Uri.fromFile(playlist).toString(),null,"HLS",profileLabel=label)
        }
    }

    fun createPlayer(context:Context):ExoPlayer {
        check(!created);created=true
        val a=DefaultAllocator(true,C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val policy=ArchiveForwardBufferPolicy().apply{bindProduction(archive.bufferProduction)}
        val p=PitwallPlayerMemoryPolicy.build(ExoPlayer.Builder(context.applicationContext),a,
            PitwallPlayerMemoryPolicy.Role.FEED,policy)
        allocator=a;player=p
        Media3MemoryOwners.register(a,"rust-feed-benchmark")
        p.setMediaSource(DashMediaSource.Factory(archive.dataSourceFactory())
            .createMediaSource(MediaItem.fromUri(HevcArchiveVodSession.MANIFEST_URI)))
        return p
    }

    fun releasePlayer(){
        val p=player?:return
        player=null
        val a=checkNotNull(allocator);allocator=null
        var released=false
        try{p.release();released=true}finally{Media3MemoryOwners.retire(a,released)}
    }
    fun scene():VideoScene {
        val columns=kotlin.math.ceil(kotlin.math.sqrt(feeds.toDouble())).toInt()
        val rows=(feeds+columns-1)/columns
        val windows=(0 until feeds).map{i->
            val row=i/columns
            val count=minOf(columns,feeds-row*columns)
            val width=800f/count;val height=600f/rows
            VideoWindow(100+i,i,(i%columns)*width,row*height,width,height,i.toFloat())
        }
        return VideoScene(800f,600f,archive.width,archive.height,feeds,windows,
            atlasColumns=archive.atlasColumns,sourceCodedWidth=archive.sourceCodedWidth,
            sourceCodedHeight=archive.sourceCodedHeight,sourceDisplayWidth=archive.sourceDisplayWidth,
            sourceDisplayHeight=archive.sourceDisplayHeight,
            sourceRects=archive.mixedSourceRects.map{app.grandvisor.scene.VideoSourceRect(it.x,it.y,it.width,it.height)},
            sourceFrameRate=fps.toDouble()).also{
            check(it.quads().size==feeds)
        }
    }
    override fun close(){
        try{check(player==null);archive.close()}finally{check(root.deleteRecursively())}
    }

    companion object {
        // 58.1 s seek + 45 s media at 1.5x + a scheduling margin; never loop.
        private const val LOGICAL_SECONDS=120
        private data class Box(val name:String,val start:Int,val end:Int)
        private fun boxes(bytes:ByteArray,start:Int=0,end:Int=bytes.size):List<Box>{
            val result=ArrayList<Box>();var at=start
            while(at<end){
                require(end-at>=8)
                val n=ByteBuffer.wrap(bytes,at,4).int
                require(n>=8&&n<=end-at)
                result.add(Box(String(bytes,at+4,4,Charsets.US_ASCII),at,at+n));at+=n
            }
            return result
        }
        private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it.toInt() and 255)}
        internal fun retime(fragment:ByteArray,sequence:Int,decodeTime:Long):ByteArray{
            val bytes=fragment.copyOf()
            val moof=boxes(bytes).first().also{require(it.name=="moof")}
            val children=boxes(bytes,moof.start+8,moof.end)
            val mfhd=children.single{it.name=="mfhd"}
            val traf=children.single{it.name=="traf"}
            val tfdt=boxes(bytes,traf.start+8,traf.end).single{it.name=="tfdt"}
            val b=ByteBuffer.wrap(bytes)
            require(mfhd.end-mfhd.start==16)
            b.putInt(mfhd.start+12,sequence)
            when(bytes[tfdt.start+8].toInt()){
                0->{require(tfdt.end-tfdt.start==16&&decodeTime in 0..0xffffffffL);b.putInt(tfdt.start+12,decodeTime.toInt())}
                1->{require(tfdt.end-tfdt.start==20);b.putLong(tfdt.start+12,decodeTime)}
                else->error("Unsupported fixture tfdt version")
            }
            return bytes
        }

        /** Research-only preflight for the exact mixed fixture. No decoder, player,
         * cache expansion or fallback is created for a rejected source geometry. */
        fun mixedAdmission(instrumentation:Instrumentation,feeds:Int,fps:Int):Boolean {
            require(feeds in setOf(4,8)&&fps in setOf(25,50))
            val assets=instrumentation.context.assets
            val manifest=JSONObject(assets.open("rust-feed/manifest.json").bufferedReader().use{it.readText()})
            check(manifest.getInt("logicalSeconds")==LOGICAL_SECONDS)
            val records=manifest.getJSONArray("sources")
            val hashes=ArrayList<String>()
            val sources=(0 until feeds).map{i->
                val q=if(i==0)"fhd1088" else "sd576"
                val name="rust-feed/$q/$fps/feed-$i.mp4"
                val metadata=(0 until records.length()).map{records.getJSONObject(it)}.single{it.getString("asset")==name}
                val bytes=assets.open(name).use{it.readBytes()}
                val digest=sha(bytes)
                require(metadata.getString("sha256")==digest&&metadata.getString("quality")==q&&
                    metadata.getInt("camera")==i&&metadata.getInt("fps")==fps)
                hashes.add(digest)
                val all=boxes(bytes);val first=all.indexOfFirst{it.name=="moof"};require(first==2)
                val report=CmafBoxInspector.inspect(bytes.copyOfRange(0,all[first].start))
                val track=report.tracks.single()
                require(track.handler=="vide"&&!track.encrypted&&report.errors.isEmpty())
                val cfg=checkNotNull(track.hevcConfiguration)
                val sps=cfg.sps.single()
                require((sps.displayWidth to sps.displayHeight)==(if(i==0)1920 to 1088 else 1024 to 576))
                require(sps.width==sps.displayWidth&&sps.height==sps.displayHeight)
                // Verify actual first fragment sample cadence, not a manifest label.
                val fragment=CmafBoxInspector.inspect(bytes.copyOfRange(all[first].start,all[first+1].end),report).fragments.single()
                require(fragment.sampleTimings.size==fps&&fragment.totalDurationTicks==track.timescale)
                app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.Source(cfg.vps.single(),sps,cfg.pps.single())
            }
            require(hashes.distinct().size==feeds)
            val fixtureSha=sha(("retime-v2|$LOGICAL_SECONDS|mixed|$fps|"+hashes.joinToString("|")).toByteArray())
            var geometryCandidates=0
            val plan=app.grandvisor.tiled.HevcMixedArchiveAtlasPlan.choose(sources,4096,
                app.grandvisor.tiled.HevcArchiveAtlasPlan.MAX_CODED_HEIGHT) { width,height ->
                geometryCandidates++
                app.grandvisor.tiled.HevcArchiveDecoderCapability.supportsClearAtlas(width,height,fps.toDouble())
            }
            val state=if(plan!=null)"ADMITTED" else if(geometryCandidates>0)"DECODER_CAPABILITY_REJECTED" else "GEOMETRY_OR_BOUNDED_SEARCH_REJECTED"
            android.util.Log.i("PitwallFeedBench","PLAN_I_SOURCE_ADMISSION quality=mixed feeds=$feeds fps=$fps fixtureSha256=$fixtureSha distinct=${hashes.distinct().size} state=$state geometryCandidates=$geometryCandidates qualification=PRODUCTION_CLEAR_HEVC_ADMISSION_NO_DECODER")
            return plan!=null
        }

        fun open(instrumentation:Instrumentation,feeds:Int,fps:Int,quality:String,logicalSeconds:Int=LOGICAL_SECONDS,directFixture:Boolean=false):RustFeedBenchmarkFixture{
            require(logicalSeconds==LOGICAL_SECONDS || (logicalSeconds==150 && feeds==4 && fps==50 && quality=="sd576"))
            require(feeds in 1..8&&fps in setOf(25,50)&&quality in setOf("sd576","hd704","fhd1088","mixed"))
            require(quality!="fhd1088"||feeds<=4)
            require(quality!="mixed"||feeds>=4)
            val assets=instrumentation.context.assets
            val manifest=JSONObject(assets.open("rust-feed/manifest.json").bufferedReader().use{it.readText()})
            check(manifest.getInt("logicalSeconds")==LOGICAL_SECONDS)
            val records=manifest.getJSONArray("sources")
            val root=java.nio.file.Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(),"rust-feed-bench").toFile()
            var owner:HevcArchiveVodSession?=null
            try{
                val hashes=ArrayList<String>()
                val inputs=(0 until feeds).map{i->
                    val sourceQuality=if(quality=="mixed")if(i==0)"fhd1088" else "sd576" else quality
                    val name="rust-feed/$sourceQuality/$fps/feed-$i.mp4"
                    val metadata=(0 until records.length()).map{records.getJSONObject(it)}.single{it.getString("asset")==name}
                    val bytes=assets.open(name).use{it.readBytes()}
                    val expectedDimensions=when(sourceQuality){
                        "sd576"->1024 to 576
                        "hd704"->1280 to 704
                        "fhd1088"->1920 to 1088
                        else->error("Unknown source quality")
                    }
                    require(metadata.getString("quality")==sourceQuality &&
                        metadata.getInt("camera")==i && metadata.getInt("fps")==fps &&
                        metadata.getInt("width")==expectedDimensions.first &&
                        metadata.getInt("height")==expectedDimensions.second)
                    val digest=sha(bytes);require(digest==metadata.getString("sha256"));hashes.add(digest)
                    val all=boxes(bytes);val first=all.indexOfFirst{it.name=="moof"};require(first==2)
                    val init=bytes.copyOfRange(0,all[first].start)
                    val report=CmafBoxInspector.inspect(init)
                    val track=report.tracks.single()
                    require(track.handler=="vide"&&!track.encrypted)
                    val timescale=checkNotNull(track.timescale)
                    val fragments=all.drop(first).chunked(2).mapIndexed{index,pair->
                        require(pair.size==2&&pair[0].name=="moof"&&pair[1].name=="mdat")
                        val fragment=bytes.copyOfRange(pair[0].start,pair[1].end)
                        val info=CmafBoxInspector.inspect(fragment,report).fragments.single()
                        require(info.sampleTimings.size==fps&&info.totalDurationTicks==timescale)
                        require(info.baseDecodeTimeTicks==index.toLong()*timescale)
                        require(info.sampleTimings.first().sampleFlags?.let{it and 0x10000L==0L}==true)
                        fragment
                    }
                    require(fragments.size==metadata.getInt("seconds")&&fragments.size>=2)
                    val dir=File(root,"feed-$i").apply{check(mkdirs())}
                    File(dir,"init.mp4").writeBytes(init)
                    for(n in 0 until logicalSeconds){
                        val media=retime(fragments[n%fragments.size],n+1,n.toLong()*timescale)
                        if(n==0||n==logicalSeconds-1){
                            val checked=CmafBoxInspector.inspect(media,report).fragments.single()
                            require(checked.baseDecodeTimeTicks==n.toLong()*timescale&&checked.totalDurationTicks==timescale)
                        }
                        File(dir,"source-$n.m4s").writeBytes(media)
                    }
                    val playlist=buildString{
                        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                        append("#EXT-X-TARGETDURATION:1\n#EXT-X-MAP:URI=\"init.mp4\"\n")
                        if(directFixture)append("#EXT-X-PROGRAM-DATE-TIME:2026-01-01T00:00:00Z\n")
                        repeat(logicalSeconds){append("#EXTINF:1.000000,\nsource-$it.m4s\n")}
                        append("#EXT-X-ENDLIST\n")
                    }
                    if(directFixture)File(dir,"fixture.m3u8").writeText(playlist)
                    val parsed=HlsPlaylistParser().parse(Uri.fromFile(File(dir,"fixture.m3u8")),
                        ByteArrayInputStream(playlist.toByteArray())) as HlsMediaPlaylist
                    HevcArchiveVodSession.Input("camera-$i",parsed,null,init,report,checkNotNull(parsed.segments.first().initializationSegment))
                }
                require(hashes.distinct().size==feeds){"Duplicated camera inputs"}
                val digest=sha(("retime-v2|$logicalSeconds|$quality|$fps|"+hashes.joinToString("|") +
                    (if(directFixture)"|PDT=2026-01-01T00:00:00Z" else "")).toByteArray())
                val session=HevcArchiveVodSession(CmafHttpReader(FileDataSource.Factory()),inputs,"camera-0")
                owner=session
                session.configureNativeBudget(instrumentation.targetContext)
                if(feeds>1)session.enableColdProbe(instrumentation.targetContext)
                val started=SystemClock.elapsedRealtime()
                session.prepare(0L)
                check(session.sourceLabels.size==feeds&&session.segmentCount==logicalSeconds)
                check(kotlin.math.abs(session.frameRate-fps)<.01)
                if(feeds>1)check(session.nativeStitchingDecision.actual==NativeStitchingSelection.Route.RUST){
                    "Rust cold composition rejected: "+session.nativeStitchingDecision.reason
                }
                if(quality=="mixed"){
                    val rects=session.mixedSourceRects
                    check(rects.size==feeds)
                    check(rects.map{it.width to it.height}==List(feeds){i->if(i==0)1920 to 1088 else 1024 to 576})
                    android.util.Log.i("PitwallFeedBench","PLAN_I_MIXED_GEOMETRY feeds=$feeds fps=$fps fixtureSha256=$digest rects="+
                        rects.joinToString(","){"${it.x}:${it.y}:${it.width}:${it.height}"}+
                        " atlas=${session.width}x${session.height}")
                }
                android.util.Log.i("PitwallFeedBench","FEED_SOURCE_READY feeds=$feeds quality=$quality fps=$fps fixtureSha256=$digest distinct=${hashes.distinct().size} route=${if(feeds==1)"PASSTHROUGH" else "RUST"} prepareMs=${SystemClock.elapsedRealtime()-started}")
                return RustFeedBenchmarkFixture(root,session,digest,feeds,fps,directFixture)
            }catch(t:Throwable){try{owner?.close()}finally{root.deleteRecursively()};throw t}
        }
    }
}

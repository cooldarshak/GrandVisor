package app.grandvisor.a7;

import android.content.res.AssetManager;
import android.content.res.AssetFileDescriptor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import static app.grandvisor.a7.PreviewStage.check;

/** Keep the Media3 audio and video timeline intact across every compressed selection. */
final class PreviewSource implements Extractor {
    static final int GOP=96;
    static final long STEP=20000;
    private final Map<String,byte[][]> clips=new ConcurrentHashMap<>();
    private final byte[] sound=new byte[1920];
    private byte[] init;
    private int width,height;
    int interval=GOP;
    boolean late;
    volatile boolean pressure, awaitingPackets, decisionPressure;
    volatile int measureEntry=-1;
    volatile long decidedAt, leadAtDecision;
    volatile int queued=-1, flushes;
    volatile long codecBytes;
    String base;
    byte[] packet(String key,int n) { return clips.get(key)[n%GOP]; }
    private TrackOutput video,audio;
    volatile boolean stopped;
    volatile long clock, bytes;
    volatile int submitted=-1, cut=-1;
    volatile String next="main";
    private String current;
    long videoLeadUs=300_000;
    private long audioPts;
    PreviewSource() {
        // 960 mono samples per picture, integral cycles. Media3 owns and clocks both tracks.
        for(int i=0;i<960;i++) {
            int value=(int)(2800*Math.sin(Math.PI*i/60));
            sound[2*i]=(byte)value;
            sound[2*i+1]=(byte)(value>>8);
        }
    }
    void add(AssetManager assets,String key) throws IOException {
        clips.put(key,readAsset(assets,key));
    }
    byte[][] readAsset(AssetManager assets,String key) throws IOException {
        MediaExtractor in=new MediaExtractor();
        try(AssetFileDescriptor fd=assets.openFd(key+".mp4")) {
            in.setDataSource(fd);
            return parse(in,key);
        } finally { in.release(); }
    }
    void received(String key, byte[] data) throws IOException {
        MediaExtractor in=new MediaExtractor();
        try {
            in.setDataSource(new android.media.MediaDataSource() {
                @Override public int readAt(long pos,byte[] out,int offset,int size) {
                    if(pos<0 || pos>=data.length) return -1;
                    int n=Math.min(size,data.length-(int)pos);
                    System.arraycopy(data,(int)pos,out,offset,n);
                    return n;
                }
                @Override public long getSize() { return data.length; }
                @Override public void close() {}
            });
            clips.put(key,parse(in,key));
        } finally { in.release(); }
    }
    void evict(String key) { clips.remove(key); }
    void publish(String key,byte[][] clip) { clips.put(key,clip.clone()); }
    private byte[][] parse(MediaExtractor in, String key) {
            in.selectTrack(0);
            MediaFormat f=in.getTrackFormat(0);
            ByteBuffer csd=f.getByteBuffer("csd-0").duplicate();
            byte[] config=new byte[csd.remaining()];
            csd.get(config);
            if(init==null) {
                init=config; width=f.getInteger("width"); height=f.getInteger("height");
            }
            check("video/hevc".equals(f.getString("mime")) && Arrays.equals(config,init)
                    && f.getInteger("width")==width && f.getInteger("height")==height,"incompatible "+key);
            ByteBuffer packet=ByteBuffer.allocateDirect(1024*1024);
            byte[][] clip=new byte[GOP][];
            for(int i=0;i<GOP;i++) {
                check(in.getSampleTime()==i*STEP && ((in.getSampleFlags()&1)!=0)==(i%interval==0),"GOP");
                packet.clear();
                int n=in.readSampleData(packet,0);
                check(n>0,"empty packet");
                clip[i]=new byte[n];
                packet.position(0); packet.get(clip[i]);
                in.advance();
            }
            check(in.getSampleTime()<0,"long group");
            return clip;
    }
    @Override public boolean sniff(ExtractorInput in) { return true; }
    @Override public void init(ExtractorOutput out) {
        video=out.track(0,C.TRACK_TYPE_VIDEO);
        audio=out.track(1,C.TRACK_TYPE_AUDIO);
        video.format(new Format.Builder().setSampleMimeType("video/hevc").setFrameRate(50)
                .setWidth(width).setHeight(height).setInitializationData(Collections.singletonList(init)).build());
        audio.format(new Format.Builder().setSampleMimeType("audio/raw").setPcmEncoding(C.ENCODING_PCM_16BIT)
                .setChannelCount(1).setSampleRate(48000).build());
        out.endTracks(); out.seekMap(new SeekMap.Unseekable(C.TIME_UNSET));
    }
    @Override public int read(ExtractorInput input, PositionHolder pos) throws IOException {
        if(stopped || Thread.currentThread().isInterrupted()) return RESULT_END_OF_INPUT;
        int n=submitted+1;
        long pts=n*STEP;
        // AudioTrack can consume the entire short video horizon before the
        // player has started its clock. Prime and refill audio independently.
        long at=clock;
        if(audioPts<=at+1_000_000) {
            audio.sampleData(new ParsableByteArray(sound),sound.length);
            audio.sampleMetadata(audioPts,C.BUFFER_FLAG_KEY_FRAME,sound.length,0,null);
            audioPts+=STEP;
        }
        if(pts>Math.max(600_000,at+videoLeadUs)) {
            if(audioPts>at+1_000_000) SystemClock.sleep(2);
            return RESULT_CONTINUE;
        }
        input.skipFully(1);
        if(n%interval==0) {
            String wanted=late ? base : next;
            if(!wanted.equals(current)) { current=wanted; if(!late) cut=n; }
        }
        byte[] packet=clips.get(current)[n%GOP];
        video.sampleData(new ParsableByteArray(packet),packet.length);
        video.sampleMetadata(pts,n%interval==0?C.BUFFER_FLAG_KEY_FRAME:0,packet.length,0,null);
        bytes+=packet.length;
        submitted=n;
        return RESULT_CONTINUE;
    }
    @Override public void seek(long pos,long time) { check(submitted<0,"unexpected seek"); }
    @Override public void release() {}
}

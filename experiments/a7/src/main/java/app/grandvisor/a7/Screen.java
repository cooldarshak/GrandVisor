package app.grandvisor.a7;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;
import android.widget.FrameLayout;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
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
import java.util.Random;

/** Isolated clear-content lower-bound screen. No dependency on the GrandVisor application. */
public final class Screen extends Activity {
    static { System.loadLibrary("schedule"); }
    static native int admit(long ptsUs, long clockUs, int independent, int current, int request);
    static final int LOOP = 480, SCREEN = 8;
    static final long STEP = 20_000L;
    static long us() { return System.nanoTime() / 1000; }
    static void log(String s) { Log.i("A7", s); }
    static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalStateException(reason);
    }
    final Handler ui = new Handler(Looper.getMainLooper());
    final FrameLayout.LayoutParams size = new FrameLayout.LayoutParams(320,96);
    FrameLayout root;
    int index;
    String order;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        setContentView(root);
        order = getIntent().getStringExtra("order");
        if (!"ABC".equals(order) && !"BCA".equals(order) && !"CAB".equals(order)) order = "ABC";
        // Negative controls for the motion and audio-progress conditions.
        require(!confirmed(1,1,7,7,1,2) && !confirmed(1,2,7,8,1,2)
                && !confirmed(1,1,7,8,1,1) && confirmed(1,1,7,8,1,2), "controls");
        // System services can recreate the activity just after emulator boot.
        // Start the lab once the foreground window has settled. No player
        // exists during this delay and no T0 is moved.
        ui.postDelayed(this::awaitWindow, 6000);
    }
    void awaitWindow() {
        if (isDestroyed() || isFinishing()) return;
        if (!hasWindowFocus()) { ui.postDelayed(this::awaitWindow,250); return; }
        next();
    }
    static boolean confirmed(int expected, int seen, int prev, int frame, int before, int head) {
        return expected > 0 && seen == expected && prev >= 0 && frame > prev && head > before;
    }
    void next() {
        if (isDestroyed() || isFinishing()) return;
        if (index == 15) { log("FINISHED"); return; }
        Cell cell = new Cell(order.charAt(index % 3), new int[]{96,48,24,10,4}[index / 3]);
        index++;
        root.addView(cell.view, size);
    }
    class Cell implements TextureView.SurfaceTextureListener, AnalyticsListener {
        final char arm;
        final int gop;
        final String id;
        final Random random;
        final TextureView view = new TextureView(Screen.this);
        final Bitmap sample = Bitmap.createBitmap(20,2, Bitmap.Config.ARGB_8888);
        final byte[][][] data = new byte[3][LOOP][];
        byte[] init;
        MediaFormat format;
        Surface surface;
        ExoPlayer player;
        AudioTrack tone;
        Thread videoThread, audioThread;
        volatile boolean done;
        volatile int requested, lastInput = -1;
        long lastProgress, lastPosition;
        int reserveUs, refills;
        volatile long playUs, chosen = -1, cut = -1;
        int current, rustCalls;
        int decoders, releases, dropped, stalls, discontinuities;
        int frame = -1, trials, target = -1, desiredPhase, firstFrame = -1;
        int audioStart, underruns, wrong, skips;
        long begun, start = -1, first, previous, maxGap, trialGap;
        int baseHead;
        String codecName = "unknown";
        Cell(char a, int g) {
            arm = a; gop = g; id = "arm="+a+" gop="+g;
            random = new Random(7149L + g);
            view.setSurfaceTextureListener(this);
        }
        void load() throws IOException {
            for (int source=0; source<3; source++) {
                MediaExtractor reader = new MediaExtractor();
                try (android.content.res.AssetFileDescriptor fd =
                             getAssets().openFd(gop+"-"+source+".mp4")) {
                    reader.setDataSource(fd);
                    reader.selectTrack(0);
                    MediaFormat f = reader.getTrackFormat(0);
                    require("video/hevc".equals(f.getString("mime")) && f.getInteger("width")==320
                            && f.getInteger("height")==96, "format");
                    ByteBuffer csd = f.getByteBuffer("csd-0").duplicate();
                    byte[] bytes = new byte[csd.remaining()];
                    csd.get(bytes);
                    if (source==0) { init = bytes; format = f; }
                    require(Arrays.equals(init,bytes),"init mismatch");
                    ByteBuffer b = ByteBuffer.allocateDirect(262144);
                    for (int i=0; i<LOOP; i++) {
                        require(reader.getSampleTime()==i*STEP,"PTS");
                        boolean key = (reader.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC)!=0;
                        require(key == (i%gop==0),"access point");
                        b.clear();
                        int n = reader.readSampleData(b,0);
                        require(n>0,"empty");
                        data[source][i] = new byte[n];
                        b.position(0);
                        b.get(data[source][i]);
                        reader.advance();
                    }
                    require(reader.getSampleTime()<0, "extra frames");
                } finally { reader.release(); }
            }
        }
        public void onSurfaceTextureAvailable(SurfaceTexture texture,int w,int h) {
            if (surface!=null) { fail(new IOException("surface recreated")); return; }
            surface = new Surface(texture);
            log("BEGIN "+id);
            new Thread(() -> {
                try {
                    load();
                    ui.post(() -> {
                        try { startPlayers(); } catch (Throwable e) { fail(e); }
                    });
                } catch (Throwable e) { fail(e); }
            }).start();
        }
        public void onSurfaceTextureSizeChanged(SurfaceTexture texture,int w,int h) {}
        public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) { return true; }

        void startPlayers() {
            begun = us();
            tone = new AudioTrack(AudioManager.STREAM_MUSIC,48000, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(19200,AudioTrack.getMinBufferSize(
                    48000,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)),AudioTrack.MODE_STREAM);
            short[] buffer = new short[960];
            for (int i=0;i<buffer.length;i++) buffer[i]=(short)(1600*Math.sin(Math.PI*i/60));
            tone.write(buffer,0,buffer.length);
            tone.play();
            audioThread = new Thread(() -> {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
                while (!done) {
                    int n = tone.write(buffer,0,buffer.length);
                    if (n!=buffer.length && !done) { fail(new IOException("audio write "+n)); return; }
                }
            });
            audioThread.start();
            if (arm=='C') {
                videoThread = new Thread(this::direct);
                videoThread.start();
            } else {
                player = new ExoPlayer.Builder(Screen.this)
                        .setLoadControl(new DefaultLoadControl.Builder()
                                .setBufferDurationsMs(1000,2000,0,0).build()).build();
                player.addAnalyticsListener(this);
                player.addListener(new Player.Listener() {
                    public void onPlayerError(PlaybackException e) { fail(e); }
                    public void onPlaybackStateChanged(int s) {
                        if (frame>=0 && s==Player.STATE_BUFFERING) {
                            stalls++;
                            // Consume the callback even if buffering begins and ends
                            // between two position polls.
                            if (arm=='B') {
                                reserveUs=Math.min(310_000,reserveUs+60_000);
                                refills++;
                            }
                        }
                    }
                    public void onPositionDiscontinuity(Player.PositionInfo oldPos,
                            Player.PositionInfo newPos,int reason) {
                        if (frame>=0) discontinuities++;
                    }
                });
                player.setVideoSurface(surface);
                // The extractor below pulls exactly the same pre-indexed samples used by C.
                player.setMediaSource(new ProgressiveMediaSource.Factory(
                        () -> new ByteArrayDataSource(new byte[65536]), () -> new Extractor[]{new Reader()})
                        .createMediaSource(MediaItem.fromUri(Uri.parse("memory://screen/local"))));
                player.prepare();
                player.play();
            }
            watchdog();
        }
        void watchdog() {
            if (done) return;
            if (player!=null) {
                long position = 1000L*player.getCurrentPosition();
                if (position!=lastPosition || lastProgress==0) {
                    lastProgress=us();
                    lastPosition=position;
                }
                if (arm=='B') {
                    // A buffered renderer can stop its own clock. Refill from a
                    // bounded reserve even if position is stationary. Keep the
                    // original T0 and include every stall in the evidence.
                    boolean hungry = frame>=0 && (player.getPlaybackState()==Player.STATE_BUFFERING
                            || us()-lastProgress>80_000);
                    if (hungry && us()-lastProgress>80_000 && reserveUs<310_000) {
                        reserveUs=Math.min(310_000,reserveUs+60_000);
                        refills++;
                    }
                    playUs=position+(hungry ? 310_000:reserveUs);
                } else {
                    playUs=position;
                }
            }
            if ((start>=0 && us()-start>6_000_000) || us()-begun>65_000_000
                    || (frame<0 && us()-begun>8_000_000) || (frame>=0 && us()-previous>5_000_000)) {
                fail(new IOException("timeout trial="+trials+" frame="+frame+" input="+lastInput));
                return;
            }
            ui.postDelayed(this::watchdog,5);
        }
        public void onVideoDecoderInitialized(EventTime e,String name,long t,long d) {
            decoders++; codecName=name;
        }
        public void onVideoDecoderReleased(EventTime e,String name) { releases++; }
        public void onDroppedVideoFrames(EventTime e,int count,long elapsed) { dropped+=count; }

        // One writer per arm. An unadmitted sample stays writable until it actually enters the queue.
        byte[] take(int n,long at) {
            long pts = n*STEP;
            int selected;
            if (arm=='A') {
                if (pts>at+350_000) return null;
                selected = n%gop==0 ? requested : current;
            } else {
                long clock = n<12 ? Math.max(at,pts) : at;
                selected = admit(pts,clock,n%gop==0 ? 1:0,current,requested);
                if (selected<0) return null;
                rustCalls++;
            }
            if (selected!=current && selected!=0) {
                chosen = us(); cut = n;
            }
            current = selected;
            lastInput = n;
            return data[selected][n%LOOP];
        }
        class Reader implements Extractor {
            TrackOutput out;
            int n;
            public boolean sniff(ExtractorInput input) { return true; }
            public void init(ExtractorOutput output) {
                out = output.track(0,C.TRACK_TYPE_VIDEO);
                out.format(new Format.Builder().setSampleMimeType("video/hevc").setWidth(320)
                        .setHeight(96).setFrameRate(50f).setInitializationData(
                                Collections.singletonList(init)).build());
                output.endTracks();
                output.seekMap(new SeekMap.Unseekable(C.TIME_UNSET));
            }
            public int read(ExtractorInput input,PositionHolder pos) throws IOException {
                if (done || Thread.currentThread().isInterrupted()) return RESULT_END_OF_INPUT;
                byte[] packet = take(n,playUs);
                if (packet==null) { SystemClock.sleep(1); return RESULT_CONTINUE; }
                input.skipFully(1);
                out.sampleData(new ParsableByteArray(packet),packet.length);
                out.sampleMetadata(n*STEP,n%gop==0 ? C.BUFFER_FLAG_KEY_FRAME:0,packet.length,0,null);
                n++;
                return RESULT_CONTINUE;
            }
            public void seek(long position,long timeUs) { require(n==0,"unexpected seek"); }
            public void release() {}
        }
        void direct() {
            MediaCodec codec = null;
            try {
                codec = MediaCodec.createDecoderByType("video/hevc");
                codecName = codec.getName(); decoders++;
                codec.configure(format,surface,null,0);
                codec.start();
                int n=0;
                int input = -1;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                baseHead = tone.getPlaybackHeadPosition();
                while (!done) {
                    long at = (tone.getPlaybackHeadPosition()-baseHead)*1000000L/48000;
                    if (input<0) input=codec.dequeueInputBuffer(0);
                    if (input>=0) {
                        byte[] packet = take(n,at);
                        if (packet!=null) {
                            codec.getInputBuffer(input).put(packet);
                            codec.queueInputBuffer(input,0,packet.length,n*STEP,
                                    n%gop==0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
                            n++; input=-1;
                        }
                    }
                    int out = codec.dequeueOutputBuffer(info,1000);
                    if (out>=0) codec.releaseOutputBuffer(out,System.nanoTime()+
                            Math.max(0,info.presentationTimeUs-at)*1000L);
                }
            } catch (Throwable e) { fail(e); }
            finally { if (codec!=null) codec.release(); }
        }
        int bar(int x) { return Color.green(sample.getPixel(x,0)); }
        int counter(int x) {
            int value=0;
            for(int b=0;b<9;b++) if(bar(x+1+b)>128) value|=1<<b;
            return value;
        }
        int requestedAt, ahead;
        public void onSurfaceTextureUpdated(SurfaceTexture texture) {
            if (done || tone==null) return;
            view.getBitmap(sample);
            long now = us();
            int stamp = counter(0);
            if (bar(0)<190 || stamp>=LOOP) { wrong++; return; }
            int nextFrame = frame<0 ? stamp : frame+(stamp-frame%LOOP+LOOP)%LOOP;
            if (nextFrame==frame) return;
            if (frame>=0 && nextFrame-frame>LOOP/2) { wrong++; return; }
            if (frame>=0) {
                skips += nextFrame-frame-1;
                maxGap = Math.max(maxGap,now-previous);
                if (start>=0) trialGap = Math.max(trialGap,now-previous);
            } else {
                log("START "+id+" firstUs="+(now-begun)+" head="+tone.getPlaybackHeadPosition());
            }
            frame=nextFrame;
            previous=now;
            int camera = bar(10)<40 ? 0 : bar(10)<135 ? 1 : 2;
            if (camera!=0 && counter(10)!=stamp) { wrong++; return; }
            if (start<0) {
                if (camera!=0 || frame<20 || tone.getPlaybackHeadPosition()==0) return;
                if (target<0) {
                    desiredPhase=random.nextInt(gop);
                    target = frame+3+Math.floorMod(desiredPhase-frame-3,gop);
                    return;
                }
                if (frame<target) return;
                int pick = 1+random.nextInt(2);
                firstFrame=-1; trialGap=0;
                audioStart=tone.getPlaybackHeadPosition();
                underruns=tone.getUnderrunCount();
                chosen=-1; cut=-1;
                requestedAt=frame;
                ahead=lastInput-frame;
                start=us();
                requested=pick;
                return;
            }
            if (camera==0) {
                if (firstFrame>=0) { wrong++; firstFrame=-1; }
                return;
            }
            if (camera!=requested) { wrong++; firstFrame=-1; return; }
            if (firstFrame<0) { first=now; firstFrame=frame; return; }
            int head=tone.getPlaybackHeadPosition();
            if (!confirmed(requested,camera,firstFrame,frame,audioStart,head)) return;
            trials++;
            log("ROW "+id+" trial="+trials+" cam="+camera+" phase="+requestedAt%gop
                    +" planned="+desiredPhase+" frame="+requestedAt+" ahead="+ahead
                    +" cut="+cut+" decisionUs="+(chosen-start)+" firstUs="+(first-start)
                    +" motionUs="+(now-start)+" gapUs="+trialGap+" headDelta="+(head-audioStart)
                    +" underruns="+(tone.getUnderrunCount()-underruns)+" decoders="+decoders
                    +" releases="+releases+" wrong="+wrong+" reserveUs="+reserveUs);
            requested=0; target=-1; start=-1;
            if (trials==SCREEN) finishCell(null);
        }
        void fail(Throwable e) { ui.post(() -> finishCell(e)); }
        void finishCell(Throwable error) {
            if (done) return;
            done=true;
            if (error!=null) Log.e("A7","FAIL "+id,error);
            log("END "+id+" n="+trials+" codec="+codecName+" decoders="+decoders+
                    " releases="+releases+" stalls="+stalls+" discontinuities="+discontinuities+
                    " wrong="+wrong+" dropped="+dropped+" skipped="+skips+" gapUs="+maxGap+
                    " underruns="+tone.getUnderrunCount()+" rust="+rustCalls
                    +" refills="+refills+" reserveUs="+reserveUs);
            ui.post(() -> {
                if (player!=null) player.release();
                new Thread(() -> {
                    try {
                        if(videoThread!=null) videoThread.join();
                        if(audioThread!=null) audioThread.join();
                    } catch (InterruptedException e) { throw new AssertionError(e); }
                    if(tone!=null) { tone.stop(); tone.release(); }
                    ui.post(() -> {
                        surface.release();
                        root.removeView(view);
                        ui.postDelayed(Screen.this::next,150);
                    });
                }).start();
            });
        }
    }
}

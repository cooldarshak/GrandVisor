package app.grandvisor.playerpilot;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Isolated, video-only, bundled synthetic fixture. No network or production playback access. */
@UnstableApi
public final class PilotActivity extends Activity {

    private static native long[] nativePlay(int fd, long length, Surface surface, String codec, String logPath);
    private static final java.util.concurrent.atomic.AtomicBoolean activeWorker=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile PilotJournal journal;
    private final app.grandvisor.probe.WorkerFailsafe failsafe=new app.grandvisor.probe.WorkerFailsafe(
        SystemClock::elapsedRealtime,()->journal==null?0L:journal.deadline,()->android.os.Process.killProcess(android.os.Process.myPid()));
    // Only the activity thread admits a new owner or starts interruption.
    // A retiring process retains ownership until it actually exits.
    private boolean retiring;
    private void releaseWorker() {
        if(retiring)return;
        retiring=true;
        failsafe.close();
        activeWorker.set(false);
    }
    private void interruptWorker(String reason) {
        if(retiring)return;
        retiring=true;
        failsafe.terminal(3000);
        new Thread(()->{
            journal.abort(reason);
            android.os.Process.killProcess(android.os.Process.myPid());
        },"pilot-interrupt").start();
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed;
    private boolean started;
    private Surface surface;
    private TextView status;
    private volatile String activeArm="Preparing";
    private android.widget.Button shareReport;
    private volatile Observation current;
    private static final String TAG = "GrandVisorPlayerPilot";
    private static final class Observation {
        final long start = SystemClock.elapsedRealtime();
        volatile long first = -1, lastTimestamp = Long.MIN_VALUE;
        volatile int frames;
        void update(long timestamp) {
            if (timestamp == lastTimestamp || timestamp <= 0) return;
            lastTimestamp = timestamp;
            if (first < 0) first = SystemClock.elapsedRealtime() - start;
            frames++;
        }
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if(!activeWorker.compareAndSet(false,true)){finish();return;}
        failsafe.start();
        boolean resumeRequested=getIntent().getBooleanExtra("resume",false);
        JSONObject previous=null, identity=null;
        try {
            if(resumeRequested){
                identity=PilotIdentity.read(this);
                File old=new File(getFilesDir(),"pilot-run");
                if(old.isDirectory())previous=new PilotJournal(this).readPrevious();
                if(!PilotResume.eligible(previous,identity)){
                    android.widget.Toast.makeText(this,"Cannot resume previous report. Run new benchmark.",android.widget.Toast.LENGTH_LONG).show();
                    releaseWorker();finish();return;
                }
            }
            PilotArchive.rotate(getFilesDir());
            journal=new PilotJournal(this);
            journal.snapshot(PilotIdentity.base().put("result","IN_PROGRESS").put("arms",new JSONArray()));
            if(identity==null)identity=PilotIdentity.read(this);
            identity.put("result","IN_PROGRESS").put("stage","WAITING_FOR_SURFACE").put("arms",new JSONArray());
            journal.snapshot(identity);
            journal.stage("WAITING_FOR_SURFACE",15_000);
        }catch(Exception failure){
            failsafe.terminal(3000);
            if(journal!=null)journal.abort("SETUP_FAILED: "+failure.getClass().getSimpleName());
            android.widget.Toast.makeText(this,"Pilot setup failed: "+failure.getClass().getSimpleName(),android.widget.Toast.LENGTH_LONG).show();
            releaseWorker();finish();return;
        }
        final JSONObject prior=previous;
        final JSONObject initialIdentity=identity;
        new Thread(()->{
            while(!journal.finished){
                if(journal.stopIfExpired(SystemClock.elapsedRealtime())){
                    android.os.Process.killProcess(android.os.Process.myPid());
                    return;
                }
                SystemClock.sleep(200);
            }
        },"pilot-watchdog").start();
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        TextureView video = new TextureView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1,-1));
        status = new TextView(this);
        status.setTextColor(android.graphics.Color.WHITE);
        status.setBackgroundColor(0x99000000);
        status.setText("Preparing synthetic A/B pilot");
        android.widget.LinearLayout chrome=new android.widget.LinearLayout(this);
        chrome.setOrientation(android.widget.LinearLayout.VERTICAL);
        chrome.addView(status,new android.widget.LinearLayout.LayoutParams(-1,-2));
        shareReport=new android.widget.Button(this);
        shareReport.setText("Share benchmark report");
        shareReport.setEnabled(false);
        chrome.addView(shareReport,new android.widget.LinearLayout.LayoutParams(-2,-2));
        android.widget.Button stop=new android.widget.Button(this);
        stop.setText("Stop benchmark");
        stop.setOnClickListener(v->{
            if(!journal.finished)interruptWorker("USER_STOP");
            else finish();
        });
        chrome.addView(stop,new android.widget.LinearLayout.LayoutParams(-2,-2));
        root.addView(chrome,new FrameLayout.LayoutParams(-1,-2));
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture texture,int width,int height) {
                if (started) return;
                started = true;
                texture.setDefaultBufferSize(320,180);
                surface = new Surface(texture);
                final Surface output = surface;
                new Thread(() -> campaign(output,prior,initialIdentity), "a21-player-pilot").start();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture,int w,int h) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                destroyed = true;
                if(!journal.finished)interruptWorker("SURFACE_DESTROYED");
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {
                Observation observation = current;
                if (observation != null) observation.update(texture.getTimestamp());
            }
        });
        PilotUi.install(this,root);
        main.post(new Runnable(){
            @Override public void run(){
                if(destroyed||journal.finished)return;
                status.setText(activeArm+" · "+journal.stage+" "+journal.nativePhase());
                main.postDelayed(this,500);
            }
        });
    }
    private static String hardwareCodec(String expectedMime) {
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (codec.isEncoder() || !codec.isHardwareAccelerated() || codec.getName().endsWith(".secure")) continue;
            for (String mime:codec.getSupportedTypes()) if (mime.equalsIgnoreCase(expectedMime)) return codec.getName();
        }
        return null;
    }
    private <T> T onMain(java.util.concurrent.Callable<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work);
        if (!main.post(task)) throw new IllegalStateException("UI dispatcher unavailable");
        try { return task.get(5,TimeUnit.SECONDS); }
        catch (java.util.concurrent.TimeoutException failure) { task.cancel(false); throw failure; }
    }
    private void campaign(Surface output,JSONObject previous,JSONObject identity) {
        boolean forceRetire=false;
        JSONArray results = new JSONArray();
        JSONObject report = identity;
        try {
            journal.stage("FIXTURE_SETUP",20_000);
            report.put("processPid",android.os.Process.myPid());
            System.loadLibrary("grandvisor_player_pilot");
            JSONArray resumedPairs=new JSONArray();
            report.put("resumedPairs",resumedPairs);
            JSONArray unavailable = new JSONArray();
            report.put("unavailableFixtures",unavailable);
            for (String fixtureName : new String[]{"single-feed-motion.mp4","synthetic-hevc-50fps.mp4"}) {
            journal.stage("OPEN_FIXTURE "+fixtureName,20_000);
            String expectedMime = fixtureName.equals("single-feed-motion.mp4") ? "video/avc" : "video/hevc";
            int expectedFrames = expectedMime.equals("video/avc") ? 40 : 200;
            String codec = hardwareCodec(expectedMime);
            if (codec == null) { unavailable.put(expectedMime); continue; }
            File fixture = new File(getCacheDir(),fixtureName);
            byte[] bytes;
            try (InputStream source = getAssets().open(fixtureName);
                 ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[8192];
                for (int n; (n=source.read(chunk))!=-1;) {
                    if (buffer.size()+n>2_000_000) throw new IllegalStateException("Synthetic fixture too large");
                    buffer.write(chunk,0,n);
                }
                bytes=buffer.toByteArray();
            }
            try (FileOutputStream target = new FileOutputStream(fixture)) { target.write(bytes); }
            StringBuilder sha = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) sha.append(String.format("%02x",b&255));

            boolean[] order = {false,true,true,false,false,true};
            for(int armIndex=0;armIndex<order.length;armIndex++){
                boolean nativeArm=order[armIndex];
                if(previous!=null&&armIndex%2==0){
                    JSONArray priorPair=PilotResume.pair(previous,fixtureName,sha.toString(),codec,armIndex/2,nativeArm);
                    if(priorPair!=null){
                        for(int j=0;j<2;j++)results.put(priorPair.getJSONObject(j));
                        resumedPairs.put(new JSONObject().put("fixture",fixtureName).put("pairIndex",armIndex/2)
                            .put("originProcessPid",priorPair.getJSONObject(0).optInt("originProcessPid")));
                        report.put("result","IN_PROGRESS").put("arms",results);
                        journal.snapshot(report);
                        journal.event("RESUMED_MATCHED_PAIR "+fixtureName+" pair="+(armIndex/2));
                        armIndex++;
                        continue;
                    }
                }
                journal.stage((nativeArm?"RUST":"MEDIA3")+" ARM "+(results.length()+1)+" "+fixtureName,35_000);
                report.put("result","IN_PROGRESS").put("arms",results).put("activeArm",nativeArm?"B_RUST_NDK":"A_MEDIA3").put("activeFixture",fixtureName);
                journal.snapshot(report);
                if (destroyed || !output.isValid()) throw new IllegalStateException("Surface unavailable");
                Thread.sleep(300); // settle callbacks from previously released decoder
                activeArm="Arm "+(results.length()+1)+" of 12 · "+(nativeArm?"B: Rust NDK":"A: Media3")+" · "+fixtureName;
                onMain(() -> { status.setText(activeArm); return null; });
                Observation observation = new Observation();
                current = observation;
                long cpuStart=android.os.Process.getElapsedCpuTime();
                JSONObject row=new JSONObject().put("arm",nativeArm?"B_RUST_NDK":"A_MEDIA3")
                    .put("fixture",fixtureName).put("fixtureSha256",sha.toString())
                    .put("pairIndex",armIndex/2).put("originProcessPid",android.os.Process.myPid())
                    .put("mime",expectedMime).put("codecRequested",codec)
                    .put("expectedFrames",expectedFrames).put("thermalStart",thermal())
                    .put("pssBeforeKiB",pss());
                try {
                    if (nativeArm) {
                        // ParcelFileDescriptor supplies an owned descriptive handle; native does not close it.
                        long[] nativeResult;
                        try (android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(fixture,
                                android.os.ParcelFileDescriptor.MODE_READ_ONLY)) {
                            nativeResult=nativePlay(fd.getFd(),fixture.length(),output,codec,journal.events().getAbsolutePath());
                        }
                        if (nativeResult==null || nativeResult.length!=4 || nativeResult[0]!=0)
                            throw new IllegalStateException("Native arm failed: "+java.util.Arrays.toString(nativeResult));
                        row.put("firstReleaseRequestMs",nativeResult[1]).put("nativeReleasedFrames",nativeResult[2])
                            .put("nativeElapsedMs",nativeResult[3]).put("codecActual",codec)
                            .put("decodedOutputCount",nativeResult[2]);
                    } else media3(fixture,output,codec,expectedMime,row);
                    row.put("result",observation.first>=0 && observation.frames >= expectedFrames*9/10 &&
                        row.optLong("decodedOutputCount",-1)>=expectedFrames*9/10 &&
                        codec.equals(row.optString("codecActual"))
                        ? "OBSERVED" : "UNVERIFIED_TEXTURE_OR_CODEC");
                } catch (Exception failure) {
                    row.put("result","FAILED").put("reason",failure.getClass().getSimpleName()+": "+failure.getMessage());
                    throw failure; // do not start a new decoder after any unconfirmed failure/retirement
                } finally {
                    current=null;
                    row.put("firstTextureUpdateMs",observation.first).put("textureUpdates",observation.frames)
                        .put("processCpuMs",android.os.Process.getElapsedCpuTime()-cpuStart)
                        .put("elapsedMs",SystemClock.elapsedRealtime()-observation.start)
                        .put("thermalEnd",thermal()).put("pssAfterKiB",pss());
                    results.put(row);
                    journal.snapshot(report);
                    journal.event("ARM_COMPLETE "+row.optString("result"));
                }
            }
            }
            JSONArray pairs=PilotComparison.compare(results);
            report.put("pairs",pairs);
            boolean complete=unavailable.length()==0 && pairs.length()==6;
            for (int i=0;i<pairs.length();i++) complete &= "MATCHED_SCREEN_ONLY".equals(pairs.getJSONObject(i).optString("status"));
            report.put("result",complete?"COMPLETE_SCREEN_ONLY":"INCOMPLETE_OR_UNQUALIFIED")
                .put("reason",complete?"NONE":unavailable.length()>0?"FIXTURE_UNAVAILABLE":
                    pairs.length()!=6?"MISSING_PAIRS":"PAIR_EVIDENCE_REJECTED");
        } catch (Throwable failure) {
            forceRetire=true;
            try { report.put("result","INCOMPLETE").put("reason",failure.toString()); } catch (Exception ignored) {}
        } finally {
            try {
                report.put("arms",results);
                try {
                    journal.snapshot(report);
                    if(!forceRetire)journal.stage("SURFACE_RELEASE",10_000);
                } finally { output.release(); }
                if(forceRetire){journal.abort("CAMPAIGN_FAILED_RETIRE_WORKER");android.os.Process.killProcess(android.os.Process.myPid());return;}
                report.put("surfaceReleased",true);
                journal.stage("REPORT_PUBLICATION",10_000);
                journal.complete(report);
                failsafe.terminal(10_000);
                // This compatibility copy is separate from the verified journal.
                try(FileOutputStream file=openFileOutput("player-pilot.json",MODE_PRIVATE)) {
                    file.write(report.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch(java.io.IOException ignored) { Log.w(TAG,"Pilot compatibility copy unavailable"); }
                main.post(() -> {
                    try {
                        if(!destroyed)setResult(RESULT_OK,new android.content.Intent().putExtra("benchmarkResult",report.optString("result")));
                        finish();
                    } finally { releaseWorker(); }
                });
            } catch (Exception failure) { Log.e(TAG,"Report failure",failure); journal.abort("REPORT_FAILURE"); android.os.Process.killProcess(android.os.Process.myPid()); }
        }
    }
    private void media3(File fixture,Surface output,String codec,String expectedMime,JSONObject row) throws Exception {
        CountDownLatch completed=new CountDownLatch(1);
        PlaybackException[] error={null};
        long[] first={-1};
        String[] actualCodec={null};
        long start=SystemClock.elapsedRealtime();
        journal.stage("MEDIA3_CREATE_CONFIGURE_PREPARE",15_000);
        ExoPlayer player=onMain(() -> {
            DefaultRenderersFactory factory=new DefaultRenderersFactory(this).setMediaCodecSelector((mime,secure,tunnel) -> {
                ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> list=new ArrayList<>();
                if (!secure && !tunnel && mime.equals(expectedMime))
                    for (var info:MediaCodecSelector.DEFAULT.getDecoderInfos(mime,false,false)) if (info.name.equals(codec)) list.add(info);
                return list;
            });
            ExoPlayer p=new ExoPlayer.Builder(this,factory).build();
            try {
                p.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
                    @Override public void onVideoDecoderInitialized(EventTime time,String decoderName,long initializedTimestampMs,long initializationDurationMs) {
                        actualCodec[0]=decoderName;
                    }
                });
                p.addListener(new Player.Listener() {
                    @Override public void onRenderedFirstFrame() { if(first[0]<0)first[0]=SystemClock.elapsedRealtime()-start; }
                    @Override public void onPlaybackStateChanged(int state) { if(state==Player.STATE_ENDED)completed.countDown(); }
                    @Override public void onPlayerError(PlaybackException e) { error[0]=e; completed.countDown(); }
                });
                p.setVideoSurface(output);
                p.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(fixture)));
                p.prepare(); p.play();
                return p;
            } catch (RuntimeException e) { p.release(); throw e; }
        });
        try {
            journal.stage("MEDIA3_DECODE",20_000);
            if (!completed.await(15,TimeUnit.SECONDS)) throw new IllegalStateException("Media3 completion timeout");
            if (error[0]!=null) throw error[0];
            row.put("firstRenderedCallbackMs",first[0])
                .put("codecActual",actualCodec[0])
                .put("decodedOutputCount",onMain(() -> {
                    var counters=player.getVideoDecoderCounters();
                    if(counters==null)return -1;
                    counters.ensureUpdated();
                    return counters.renderedOutputBufferCount;
                }));
        } finally {
            try { journal.stage("MEDIA3_RELEASE",10_000); }
            finally { onMain(() -> { player.release(); return null; }); }
        }
    }
    private int thermal() {
        android.os.PowerManager power=getSystemService(android.os.PowerManager.class);
        return power==null?-1:power.getCurrentThermalStatus();
    }
    private static int pss() {
        android.os.Debug.MemoryInfo memory=new android.os.Debug.MemoryInfo();
        android.os.Debug.getMemoryInfo(memory);
        return memory.getTotalPss();
    }
    @Override public void onDestroy() {
        destroyed=true;
        if(journal!=null&&!journal.finished)interruptWorker("PLAYBACK_ACTIVITY_DESTROYED");
        super.onDestroy();
    }
}

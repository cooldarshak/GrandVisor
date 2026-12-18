package app.grandvisor;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.Keep;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Compare bounded clear replay video and programme audio on sequential
 * Media3 and Rust NDK arms using the same encoded samples and codec. */
@Keep @androidx.annotation.OptIn(markerClass=UnstableApi.class)
public final class PlanA23ReplayProbeActivity extends Activity {
    static final int ADAPTIVE_GROUP_LIMIT_BYTES=32_000_000;
    private static native int nativeStabilizeDates(int fd);
    private static native long nativeQueueWindow(long operation,long[] out);
    private static native long[] nativePlay(int fd,long length,Surface surface,String codec,String logPath);
    private static native long[] nativeRapidSeek(int fd,long length,Surface surface,String codec,String logPath,
            long firstBoundaryUs,long secondBoundaryUs,long endUs);
    private static native long[] nativeSeek(int fd,long length,Surface surface,String codec,String logPath,long durationUs);
    private static native long[] nativeHttp(int fd,long length,Surface surface,String codec,String logPath,String url,long cutoverUs);
    private static native boolean nativeHigherRendition(long estimateBps,long demandBps,boolean alreadyHigh);
    private static native long[] nativeAdaptive(int fd,long length,Surface surface,String codec,String logPath);
    private static native long[] nativeReplayCutover(int fd,long length,Surface surface,String codec,String logPath,long cutoverUs);
    private static native long[] nativeProgrammeSeek(int fd,long length,String codec,String logPath,long durationUs);
    private static native long[] nativeProgrammeAudio(int fd,long length,String codec,String logPath);
    private static native long[] nativeProgrammeAvV3(int fd,long length,Surface surface,String videoCodec,String audioCodec,long cutoverUs,String loopbackUrl,String logPath,long seekDurationUs,boolean streaming);
    private long sampleDurationUs;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final AtomicBoolean finished=new AtomicBoolean();
    private final ReplayPhaseDeadline phases=new ReplayPhaseDeadline();
    private final app.grandvisor.probe.WorkerFailsafe failsafe=new app.grandvisor.probe.WorkerFailsafe(
        SystemClock::elapsedRealtime,phases::deadlineMs,()->android.os.Process.killProcess(android.os.Process.myPid()));
    private ReplayWorkerLease workerLease;
    private void releaseJournal() {
        failsafe.close();
        ReplayWorkerLease lease=workerLease;
        workerLease=null;
        if (lease!=null) try { lease.close(); }
        catch (IOException error) { android.util.Log.w("PitwallPlayerProbe","Lease close failed",error); }
    }
    private final long probeStartedMs = SystemClock.elapsedRealtime();
    private volatile Observation current;
    private boolean policyRegistered;
    private final ReplayPolicy policyChanges = new ReplayPolicy();
    private volatile int armThermal;
    private volatile boolean thermalChanged;
    private android.os.PowerManager power;
    private android.os.PowerManager.OnThermalStatusChangedListener thermalListener;
    private File raw,normalized,extraRaw,extraNormalized,programmeRaw,programmeNormalized,programmeSeekSample,programmeAv,switchRaw,switchNormalized,
        renditionRaw,renditionNormalized,adaptiveDirectory,events,reportFile;
    private TextView status;
    private String snapshot="{}";
    private JSONObject priorReport;
    private volatile boolean backgrounded;
    private volatile boolean userCancelled;
    private boolean started,admitted;
    private static class Observation {
        final long start=SystemClock.elapsedRealtime();
        volatile long first=-1,last=Long.MIN_VALUE;
        volatile long firstTextureNs, lastTextureNs;
        volatile long lastUpdateMs=-1, maxTextureUpdateGapMs;
        volatile int frames;
        PlanA25LoopbackOrigin origin;
        SeekTextureTrace seekTrace;
        void update(long timestamp){
            if(timestamp<=0||timestamp==last)return;
            long now=SystemClock.elapsedRealtime();
            last=timestamp;
            lastTextureNs=System.nanoTime();
            if(seekTrace!=null)seekTrace.updated(timestamp,lastTextureNs);
            if(first<0){first=now-start;firstTextureNs=lastTextureNs;}
            if(lastUpdateMs>=0)maxTextureUpdateGapMs=Math.max(maxTextureUpdateGapMs,now-lastUpdateMs);
            lastUpdateMs=now;
            frames++;
            if (frames==2 && origin!=null) origin.outputAdvanced();
        }
    }
    private synchronized void checkpoint(JSONObject report) throws Exception{
        requireActivePhase();
        if(workerLease==null)throw new IOException("Replay journal retired");
        report.put("principalVideoCoverage",PlanA25PlayerComparison.coverage(report));
        VideoThermalBudget.Policy policy = policyChanges.getSnapshot();
        if (policy.getGenerationNs() >= 0) {
            report.put("thermalPolicyGenerationNs",policy.getGenerationNs())
                .put("thermalPlaybackAdaptation",policy.getEnabled());
        }
        report.put("workerJournalLease",true).put("lastStage",phases.stage())
            .put("checkpointElapsedMs",SystemClock.elapsedRealtime())
            .put("probeElapsedMs",SystemClock.elapsedRealtime()-probeStartedMs);
        String next=report.toString();
        persist(next);
        requireActivePhase();
        snapshot=next;
    }
    private void persist(String json)throws IOException {
        byte[] bytes=json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(bytes.length==0||bytes.length>8*1024*1024)throw new IOException("Replay report size invalid");
        android.util.AtomicFile file=new android.util.AtomicFile(reportFile);
        FileOutputStream out=file.startWrite();
        try{out.write(bytes);file.finishWrite(out);}
        catch(IOException|RuntimeException failure){file.failWrite(out);throw failure;}
        if(!java.util.Arrays.equals(file.readFully(),bytes))throw new IOException("Replay report readback failed");
    }
    private void requireActivePhase(){
        if(finished.get())throw new IllegalStateException("Comparison stopped");
        if(phases.expired(SystemClock.elapsedRealtime())){
            abort("WATCHDOG_TIMEOUT");
            throw new IllegalStateException("Comparison deadline expired");
        }
    }
    private synchronized boolean complete(JSONObject report)throws Exception{
        checkpoint(report);
        return finished.compareAndSet(false,true);
    }
    private synchronized void phase(String name,long budget){
        requireActivePhase();
        if(!phases.enter(name,SystemClock.elapsedRealtime(),budget)){
            abort("WATCHDOG_TIMEOUT");
            throw new IllegalStateException("Comparison deadline expired");
        }
        main.post(()->{if(!finished.get())status.setText(name);});
        try(FileOutputStream out=new FileOutputStream(events,true)){
            out.write((SystemClock.elapsedRealtime()+" "+name+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }catch(Exception ignored){}
    }
    <T>T onMain(Callable<T> f)throws Exception{
        FutureTask<T> task=new FutureTask<>(f);
        if(!main.post(task))throw new IOException("Main dispatcher unavailable");
        try{return task.get(8,TimeUnit.SECONDS);}
        catch(TimeoutException failure){task.cancel(false);throw failure;}
    }
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        androidx.core.content.ContextCompat.registerReceiver(this, policyChanges,
            new android.content.IntentFilter(VideoThermalBudget.POLICY_CHANGED),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        policyRegistered = true;
        policyChanges.request(this);
        String token=getIntent().getStringExtra("token");
        String codec=getIntent().getStringExtra("codec");
        if(token==null||!token.matches("[0-9a-f-]{36}")||codec==null||codec.isEmpty()){finish();return;}
        raw=new File(getCacheDir(),"a23-"+token+".fmp4");
        normalized=new File(getCacheDir(),"a23-"+token+".mp4");
        extraRaw=new File(getCacheDir(),"a23-"+token+"-extra.fmp4");
        extraNormalized=new File(getCacheDir(),"a23-"+token+"-extra.mp4");
        programmeRaw=new File(getCacheDir(),"a23-"+token+"-programme.fmp4");
        programmeNormalized=new File(getCacheDir(),"a23-"+token+"-programme.m4a");
        programmeSeekSample=new File(getCacheDir(),"a23-"+token+"-programme-seek.m4a");
        programmeAv=new File(getCacheDir(),"a23-"+token+"-programme-av.mp4");
        switchRaw=new File(getCacheDir(),"a23-"+token+"-switch.fmp4");
        switchNormalized=new File(getCacheDir(),"a23-"+token+"-switch.mp4");
        renditionRaw=new File(getCacheDir(),"a23-"+token+"-rendition.fmp4");
        renditionNormalized=new File(getCacheDir(),"a23-"+token+"-rendition.mp4");
        adaptiveDirectory=new File(getCacheDir(),"a23-"+token+"-adaptive");
        events=new File(getFilesDir(),"a23-"+token+"-events.log");
        reportFile=new File(getFilesDir(),"a23-last.json");
        if(!raw.isFile()||raw.length()>32_000_000){finish();return;}
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root=new FrameLayout(this);
        TextureView video=new TextureView(this);root.addView(video,new FrameLayout.LayoutParams(-1,-1));
        status=new TextView(this);status.setTextColor(-1);status.setBackgroundColor(0xcc000000);
        android.widget.LinearLayout chrome=new android.widget.LinearLayout(this);chrome.setOrientation(android.widget.LinearLayout.VERTICAL);
        chrome.addView(status);android.widget.Button stop=new android.widget.Button(this);stop.setText("Stop replay A/B test");
        stop.setOnClickListener(v->{userCancelled=true;abort("USER_STOP");});chrome.addView(stop);
        root.addView(chrome,new FrameLayout.LayoutParams(-1,-2));
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v,i)->{
            android.graphics.Insets safe=i.getInsets(android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);return android.view.WindowInsets.CONSUMED;
        });
        try{
            workerLease=ReplayWorkerLease.acquire(getFilesDir());
            if(workerLease==null){finish();return;}
            failsafe.start();
            phases.enter("SETUP",SystemClock.elapsedRealtime(),20_000);
            try {
                if (reportFile.isFile() && reportFile.length()<=8L*1024*1024)
                    priorReport=new JSONObject(new String(new android.util.AtomicFile(reportFile).readFully(),
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception ignored) { priorReport=null; }
            JSONObject setup=new JSONObject().put("probeSchema",31)
                .put("workerPid",android.os.Process.myPid()).put("startedUtcMs",System.currentTimeMillis())
                .put("sourceIdentity",getIntent().getStringExtra("sourceIdentity"))
                .put("result","IN_PROGRESS").put("scope","AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP")
                .put("token",token).put("sourceSha",BuildConfig.SOURCE_SHA).put("device",android.os.Build.FINGERPRINT)
                .put("requestedCodec",codec).put("feedCount",getIntent().getIntExtra("feedCount",-1))
                .put("replayPositionMs",getIntent().getLongExtra("replayPositionMs",-1)).put("group",getIntent().getIntExtra("group",-1))
                .put("physicalPresentation","UNVERIFIED").put("promotion","NONE");
            try { priorReport=PlanA25PlayerComparison.pendingWarm(priorReport,setup); }
            catch (Exception malformed) { priorReport=null; }
            checkpoint(setup.put("pendingWarm",priorReport));
        }catch(Exception e){
            if(!finished.get()){releaseJournal();raw.delete();finish();}
            return;
        }
        power=getSystemService(android.os.PowerManager.class);
        if(power!=null){
            thermalListener=value->{if(current!=null&&value!=armThermal)thermalChanged=true;};
            power.addThermalStatusListener(thermalListener);
        }
        admitted=true;phase("Waiting for output surface",15000);
        new Thread(()->{while(!finished.get()){
            if(phases.expired(SystemClock.elapsedRealtime())){abort("WATCHDOG_TIMEOUT");return;}
            SystemClock.sleep(150);
        }},"a23-watchdog").start();
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener(){
            public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){
                if(started)return;started=true;Surface surface=new Surface(t);
                new Thread(()->campaign(surface,codec),"a23-replay-compare").start();
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture t){if(!finished.get())abort(userCancelled?"USER_STOP":backgrounded?"BACKGROUND_SURFACE_LOST":"SURFACE_DESTROYED");return true;}
            public void onSurfaceTextureUpdated(SurfaceTexture t){Observation o=current;if(o!=null)o.update(t.getTimestamp());}
        });
        setContentView(root);root.requestApplyInsets();
    }
    /** Remux exact clear samples to a zero-time local MP4. Never decrypt,
     * transcode or store the replay outside private temporary cache. */
    private record NormalizedSample(int samples,long durationUs) {}
    private int normalize(File input,File output)throws Exception{
        NormalizedSample sample=normalizeTrack(input,output,"video/hevc",32_000_000,8_000_000);
        // The platform muxer may stamp wall time into its new MP4. Normalize
        // only the private, verified clear copy before either engine sees it.
        // Unknown layouts keep their original bytes and full SHA-256 check.
        try (android.os.ParcelFileDescriptor file=android.os.ParcelFileDescriptor.open(
                output,android.os.ParcelFileDescriptor.MODE_READ_WRITE)) {
            if (nativeStabilizeDates(file.getFd())<0) throw new IOException("Comparison sample date write failed");
        }
        sampleDurationUs=sample.durationUs();
        return sample.samples();
    }

    private static NormalizedSample normalizeTrack(File input,File output,String mime,int maxBytes,int maxSampleBytes)throws Exception{
        return normalizeTrack(input,output,mime,maxBytes,maxSampleBytes,10_000_000);
    }

    private static NormalizedSample normalizeTrack(File input,File output,String mime,int maxBytes,int maxSampleBytes,
                                                   long audioLimitUs)throws Exception{
        ReplayProbeWindow window=new ReplayProbeWindow();
        if(!input.isFile()||input.length()<1||input.length()>maxBytes)throw new IOException("Sample size outside probe budget");
        MediaExtractor ex=new MediaExtractor();MediaMuxer mux=null;boolean begun=false;
        try{
            ex.setDataSource(input.getAbsolutePath());
            if(ex.getTrackCount()!=1)throw new IOException("Expected a single clear track");
            MediaFormat format=ex.getTrackFormat(0);
            if(!mime.equals(format.getString(MediaFormat.KEY_MIME)))throw new IOException("Unexpected sample format");
            if(format.containsKey("drm-init-data"))throw new IOException("Protected sample not admitted");
            ex.selectTrack(0);
            mux=new MediaMuxer(output.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track=mux.addTrack(format);mux.start();begun=true;
            ByteBuffer buffer=ByteBuffer.allocateDirect(maxSampleBytes);
            long origin=-1;int count=0;
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            for(;;){
                int flags=ex.getSampleFlags();long time=ex.getSampleTime();
                if(time<0)break;
                if((flags&MediaExtractor.SAMPLE_FLAG_ENCRYPTED)!=0)throw new IOException("Encrypted sample rejected");
                if(count==0&&mime.startsWith("video/")&&(flags&MediaExtractor.SAMPLE_FLAG_SYNC)==0)throw new IOException("Source fragment lacks sync sample");
                if(origin<0)origin=time;
                long relative=time-origin;
                if(relative>audioLimitUs&&mime.startsWith("audio/"))break;
                if(relative<0||relative>10_000_000)throw new IOException("Sample time outside bounded window");
                buffer.clear();int size=ex.readSampleData(buffer,0);
                if(size<=0||size>buffer.capacity())throw new IOException("Invalid sample size");
                info.set(0,size,relative,(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
                mux.writeSampleData(track,buffer,info);count++;
                window.include(relative);
                if(count>1200||output.length()>maxBytes)throw new IOException("Sample budget exceeded");
                if(!ex.advance())break;
            }
            mux.stop();begun=false;
            if(count<10||output.length()>maxBytes)throw new IOException("Incomplete sample");
            return new NormalizedSample(count,window.exclusiveEnd());
        }finally{ex.release();if(mux!=null){if(begun)try{mux.stop();}catch(Exception ignored){}mux.release();}}
    }
    private void campaign(Surface surface,String codec){
        try{
            phase("Checking playback settings",10000);
            if (!policyChanges.awaitReady(8000)) throw new IOException("PLAYBACK_POLICY_UNAVAILABLE");
            phase("Preparing actual clear replay sample",20000);
            System.loadLibrary("pitwall_g0");
            int count=normalize(raw,normalized);raw.delete();
            JSONObject report=new JSONObject(snapshot).put("apkSha256",sha(new File(getApplicationInfo().sourceDir))).put("sampleFrames",count)
                .put("sampleBytes",normalized.length()).put("sampleSha256",sha(normalized));
            JSONArray rows=new JSONArray();
            report.put("arms",rows).put("sampleDurationUs",sampleDurationUs);
            boolean rustFirst=(report.getString("token").hashCode()&1)!=0;
            boolean resume=PlanA25PlayerComparison.resumeScope(priorReport,report);
            JSONArray priorArms=resume?priorReport.optJSONArray("arms"):null;
            if (resume) rustFirst=priorReport.optBoolean("rustFirst",rustFirst);
            else report.remove("pendingWarm");
            report.put("rustFirst",rustFirst).put("resumedWarmPairs",0);
            boolean[] order=PlanA25PlayerComparison.order(rustFirst,5);
            for(int i=0;i<order.length;i++){
                boolean rust=order[i];
                if (i>=2 && i%2==0 && priorArms!=null &&
                    PlanA25PlayerComparison.reusableWarmPair(priorArms.optJSONObject(i),priorArms.optJSONObject(i+1),rust,thermal(),policyChanges.getSnapshot().getEnabled())) {
                    for (int j=i;j<=i+1;j++) {
                        JSONObject prior=priorArms.getJSONObject(j);
                        if (!prior.has("originRun")) prior.put("originRun",priorReport.optString("token"));
                        rows.put(prior);
                    }
                    report.put("resumedWarmPairs",report.optInt("resumedWarmPairs")+1)
                        .put("pairs",pairedRows(rows,false,true));
                    checkpoint(report);
                    i++;
                    continue;
                }
                phase("Decode arm "+(i+1)+"/"+order.length+" "+(rust?"Rust NDK":"Media3"),35000);
                report.put("activeArm",i+1).put("activeEngine",rust?"RUST_NDK":"MEDIA3");checkpoint(report);
                rows.put(runArm(surface,codec,rust,count,false,null).put("cohort",i<2?"INITIAL_PAIR":"WARM"));
                report.put("pairs",pairedRows(rows,false,true)).put("lastRetiredArm",i+1);
                checkpoint(report);
            }
            report.remove("pendingWarm");
            priorReport=null;
            JSONArray pairs=pairedRows(rows,false,true);
            report.put("pairs",pairs);
            JSONArray seekRows=new JSONArray();
            report.put("seekArms",seekRows).put("seekScope","IN_SESSION_CLEAR_LOCAL_VIDEO_FRAME_SUBMISSION");
            if(sampleDurationUs>=2_000_000){
                boolean[] seekOrder=PlanA25PlayerComparison.order(!rustFirst,2);
                for(int i=0;i<seekOrder.length;i++){
                    boolean rust=seekOrder[i];
                    phase("Seek arm "+(i+1)+"/"+seekOrder.length+" "+(rust?"Rust NDK":"Media3"),35000);
                    checkpoint(report);
                    seekRows.put(runArm(surface,codec,rust,count,true,null));
                    checkpoint(report);
                }
                report.put("seekPairs",pairedRows(seekRows,true,false));
            }else report.put("seekUnavailableReason","SAMPLE_SHORTER_THAN_TWO_SECONDS");
            JSONObject cutover=runCameraCutoverPhase(report,surface,codec,rustFirst);
            JSONObject sync=runProgrammeAvPhase(report,surface,codec,rustFirst,cutover.optLong("boundaryUs",-1));
            JSONObject programme=runProgrammePhase(report,!rustFirst);
            JSONArray httpPairs=runHttpPhase(report,surface,codec,count,rustFirst,false);
            JSONArray recoveryPairs=runHttpPhase(report,surface,codec,count,!rustFirst,true);
            JSONArray startupPairs=runHttpPhase(report,surface,codec,count,rustFirst,false,
                PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT);
            JSONArray movingPairs=runHttpPhase(report,surface,codec,count,!rustFirst,false,
                PlanA25LoopbackOrigin.FaultMode.DURING_OUTPUT);
            runRenditionPhase(report,surface,codec,count,rustFirst);
            JSONObject adaptive=runAdaptivePhase(report,surface,codec,!rustFirst);
            if(!report.has("rapidSeekArms"))runIndependentRapidSeek(report,surface,codec,count,rustFirst);
            boolean clocked=publicationPhase(report,surface,codec,count,!rustFirst);
            if(extraRaw.isFile()){
                phase("Preparing second cached replay sample",20000);
                JSONObject extra=new JSONObject();
                int extraCount=0;
                try{
                    extraCount=normalize(extraRaw,extraNormalized);
                }catch(Exception rejected){
                    extra.put("availability","CACHED_SAMPLE_REMUX_REJECTED").put("reason",rejected.getClass().getSimpleName());
                }finally{extraRaw.delete();}
                report.put("secondSample",extra);
                if(extraCount>0){
                    String extraSha=sha(extraNormalized);
                    if(extraSha.equals(report.getString("sampleSha256")))extra.put("availability","DUPLICATE_SAMPLE");
                    else{
                        normalized.delete();
                        normalized=extraNormalized;
                        JSONArray extraRows=new JSONArray();
                        extra.put("availability","AVAILABLE").put("sampleSha256",extraSha)
                            .put("sampleFrames",extraCount).put("sampleDurationUs",sampleDurationUs).put("arms",extraRows);
                        boolean[] extraOrder=PlanA25PlayerComparison.order(!rustFirst,2);
                        for(int i=0;i<extraOrder.length;i++){
                            phase("Second sample arm "+(i+1)+"/"+extraOrder.length,35000);
                            extraRows.put(runArm(surface,codec,extraOrder[i],extraCount,false,null));
                            checkpoint(report);
                        }
                        extra.put("pairs",pairedRows(extraRows,false,false));
                    }
                }
            }else report.put("secondSample",new JSONObject().put("availability","NO_CACHED_NEIGHBOUR"));
            JSONObject remoteSeek=sync.optJSONObject("httpSeek");
            boolean superseded=sync.optBoolean("seekMatched") && remoteSeek!=null && remoteSeek.optBoolean("seekMatched");
            boolean cameraWithAudio=PlanA25PlayerComparison.cameraWithProgramme(cutover,sync);
            JSONArray gaps=new JSONArray().put("PLAYER_OWNED_LIVE_PROVIDER_ABR").put("DRM").put("CAST");
            if(!superseded)gaps.put("SYNCHRONIZED_AV_RAPID_SEEK");
            if(!cameraWithAudio)gaps.put("CAMERA_CUTOVER_WITH_PROGRAMME");
            report.put("playerCapabilityGaps",gaps);
            report.put("productionRouteCoverage",new JSONObject()
                .put("clearAdaptiveReplay",adaptive.optString("result"))
                .put("clockedPublication",clocked?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                .put("synchronizedRapidAvSeek",superseded?"MATCHED_LOCAL_AND_HTTP_SCREEN_ONLY":"UNVERIFIED")
                .put("liveProviderAdaptivePlayback","PRODUCTION_PROVIDER_RUNTIME_UNAVAILABLE")
                .put("cameraCutoverWithProgramme",cameraWithAudio?"MATCHED_LOCAL_AND_HTTP_SCREEN_ONLY":"UNVERIFIED")
                .put("protectedPlayback","MEDIA3_SECURE_CODEC_AND_LICENCE_PATH_ONLY")
                .put("cast","PRODUCTION_RECEIVER_PATH_ONLY")
                .put("promotionEligible",false));
            boolean qualified=seekRows.length()==4&&programme.optBoolean("seekMatched")&&"MATCHED_PROGRAMME_AUDIO_SCREEN".equals(programme.optString("result"))&&
                "MATCHED_CAMERA_CUTOVER_SCREEN".equals(cutover.optString("result"))&&
                "MATCHED_PROGRAMME_AV_SCREEN".equals(sync.optString("result"))&&
                "MATCHED_FORCED_RENDITION_SCREEN".equals(report.getJSONObject("renditionChange").optString("result"))&&
                "MATCHED_ADAPTIVE_REPLAY_SCREEN".equals(adaptive.optString("result")) &&
                adaptive.optBoolean("continuousAdaptation") && report.optBoolean("rapidSeekMatched");
            for(int i=1;i<pairs.length();i++)qualified&=pairs.getJSONObject(i).optString("status").equals("MATCHED_SCREEN_ONLY");
            JSONArray seekPairs=report.optJSONArray("seekPairs");
            if(seekPairs!=null)for(int i=0;i<seekPairs.length();i++)qualified&=seekPairs.getJSONObject(i).optString("status").equals("MATCHED_SCREEN_ONLY");
            for(JSONArray transportPairs:new JSONArray[]{httpPairs,recoveryPairs,startupPairs,movingPairs})
                for(int i=0;i<transportPairs.length();i++)
                    qualified&=transportPairs.getJSONObject(i).optString("status").equals("MATCHED_SCREEN_ONLY");
            JSONObject coverage=PlanA25PlayerComparison.coverage(report);
            qualified &= PlanA25PlayerComparison.completeVideoCoverage(coverage);
            qualified &= clocked && cameraWithAudio;
            report.put("principalVideoCoverage",coverage)
                .put("result",qualified?"COMPLETE_SCREEN_ONLY":"COMPLETE_WITH_UNVERIFIED_PAIRS");
            phase("Retiring output",10000);
            surface.release();
            report.put("surfaceReleased",true);
            if(complete(report)){
                failsafe.terminal(10_000);
                cleanup();
                exportReport();
                main.post(()->{
                    try { finish(); }
                    finally { releaseJournal(); }
                });
            }
        }catch(Throwable error){abort(error.getClass().getSimpleName()+": "+String.valueOf(error.getMessage()));}
    }
    private int prepareCameraCutover(long boundaryUs)throws Exception{
        if(boundaryUs<200_000||boundaryUs>9_000_000||!switchRaw.isFile()||switchRaw.length()>ReplayProbeWindow.GROUP_BYTES)
            throw new IOException("Replay camera cutover outside the fixture budget");
        MediaExtractor incumbent=new MediaExtractor(), candidate=new MediaExtractor();
        try{
            incumbent.setDataSource(normalized.getAbsolutePath());
            candidate.setDataSource(switchRaw.getAbsolutePath());
            if(incumbent.getTrackCount()!=1||candidate.getTrackCount()!=1)throw new IOException("Single video track required");
            MediaFormat before=incumbent.getTrackFormat(0), after=candidate.getTrackFormat(0);
            if(!"video/hevc".equals(before.getString(MediaFormat.KEY_MIME))||
                !"video/hevc".equals(after.getString(MediaFormat.KEY_MIME))||
                before.getInteger(MediaFormat.KEY_WIDTH)!=after.getInteger(MediaFormat.KEY_WIDTH)||
                before.getInteger(MediaFormat.KEY_HEIGHT)!=after.getInteger(MediaFormat.KEY_HEIGHT)||
                before.containsKey("drm-init-data")||after.containsKey("drm-init-data"))
                throw new IOException("Incompatible camera formats");
            for(String key:new String[]{"csd-0","csd-1","csd-2"}){
                if(!java.util.Objects.equals(before.getByteBuffer(key),after.getByteBuffer(key)))
                    throw new IOException("Camera codec data changed");
            }
            incumbent.selectTrack(0);
            candidate.selectTrack(0);
            MediaMuxer mux=new MediaMuxer(switchNormalized.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean started=false;
            try{
                int track=mux.addTrack(before);
                mux.start();
                started=true;
                ByteBuffer buffer=ByteBuffer.allocateDirect(8_000_000);
                int a=writeCutoverSequence(incumbent,mux,track,buffer,0,boundaryUs);
                int b=writeCutoverSequence(candidate,mux,track,buffer,boundaryUs,10_000_001L);
                mux.stop();
                started=false;
                if(a<10||b<10||switchNormalized.length()>ReplayProbeWindow.SEQUENCE_BYTES)
                    throw new IOException("Incomplete camera cutover fixture");
                return a+b;
            }finally{if(started)try{mux.stop();}catch(IllegalStateException ignored){}mux.release();}
        }finally{incumbent.release();candidate.release();}
    }

    private static int writeCutoverSequence(MediaExtractor extractor,MediaMuxer mux,int track,
                                             ByteBuffer buffer,long start,long end)throws IOException{
        return writeCutoverSequence(extractor,mux,track,buffer,start,end,null);
    }

    private static int writeCutoverSequence(MediaExtractor extractor,MediaMuxer mux,int track,ByteBuffer buffer,
                                             long start,long end,ByteBuffer parameterSets)throws IOException{
        long origin=extractor.getSampleTime();
        if(origin<0)throw new IOException("Camera sample empty");
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        int count=0;
        for(long pts=extractor.getSampleTime();pts>=0;pts=extractor.getSampleTime()){
            long outputPts=pts-origin+start;
            if(outputPts>=end)break;
            int flags=extractor.getSampleFlags();
            if(outputPts<start||count==0&&(flags&MediaExtractor.SAMPLE_FLAG_SYNC)==0||
                (flags&MediaExtractor.SAMPLE_FLAG_ENCRYPTED)!=0||extractor.getSampleSize()>buffer.capacity())
                throw new IOException("Camera sample outside the clear random access boundary");
            buffer.clear();
            int prefix=count==0&&parameterSets!=null?parameterSets.remaining():0;
            if(prefix>buffer.capacity()-extractor.getSampleSize())throw new IOException("Parameter set overflow");
            int size=extractor.readSampleData(buffer,prefix);
            if(size<=0||size>buffer.capacity()-prefix||count>=600)throw new IOException("Camera sample overflow");
            if(prefix>0){
                buffer.clear();
                buffer.put(parameterSets.duplicate());
                size+=prefix;
                buffer.position(0).limit(size);
            }
            info.set(0,size,outputPts,(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
            mux.writeSampleData(track,buffer,info);
            count++;
            if(!extractor.advance())break;
        }
        return count;
    }

    private JSONObject runCameraCutoverPhase(JSONObject report,Surface surface,String codec,boolean rustFirst)throws Exception{
        long boundary=getIntent().getLongExtra("switchCutoverUs",-1);
        String availability=getIntent().getStringExtra("switchDisposition");
        JSONObject summary=new JSONObject().put("scope","ADJACENT_AUTHORIZED_CAMERA_GROUPS_OVER_PRIVATE_HTTP");
        summary.put("groupCapBytes",ReplayProbeWindow.GROUP_BYTES)
            .put("sequenceCapBytes",ReplayProbeWindow.SEQUENCE_BYTES)
            .put("candidateBytes",getIntent().getLongExtra("switchBytes",-1))
            .put("candidateGroup",getIntent().getIntExtra("switchGroup",-1))
            .put("replacedSlot",getIntent().getIntExtra("switchSlot",-1))
            .put("programmeGroupUs",boundary);
        report.put("cameraCutover",summary);
        if(!"AVAILABLE".equals(availability)||!switchRaw.isFile()){
            summary.put("result","UNAVAILABLE").put("reason",availability==null?"NO_CAPTURE_RECEIPT":availability);
            return summary;
        }
        phase("Preparing recorded camera cutover",18000);
        int frames;
        try{frames=prepareCameraCutover(boundary);}
        catch(Exception unavailable){
            summary.put("result","UNAVAILABLE").put("reason","CAMERA_CUTOVER_REMUX_REJECTED").put("fixtureFailure",fixtureFailure(unavailable));
            checkpoint(report);
            return summary;
        }finally{switchRaw.delete();}
        JSONArray rows=new JSONArray(),pairs=new JSONArray();
        summary.put("result","IN_PROGRESS").put("boundaryUs",boundary).put("frames",frames)
            .put("sha256",sha(switchNormalized)).put("arms",rows).put("pairs",pairs);
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        boolean qualified=true;
        for(int i=0;i<order.length;i++){
            boolean rust=order[i];
            phase("Recorded camera cutover arm "+(i+1)+"/"+order.length,35000);
            checkpoint(report);
            try(PlanA25LoopbackOrigin origin=new PlanA25LoopbackOrigin(switchNormalized,false)){
                rows.put(runArm(surface,codec,rust,frames,false,origin,switchNormalized,boundary));
            }
            if(i%2==1){
                JSONObject first=rows.getJSONObject(i-1),second=rows.getJSONObject(i);
                String reason=PlanA25PlayerComparison.rejection(rust?first:second,rust?second:first);
                qualified&=reason==null;
                pairs.put(new JSONObject().put("firstEngine",first.getString("arm"))
                    .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                    .put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        summary.put("result",qualified?"MATCHED_CAMERA_CUTOVER_SCREEN":"UNVERIFIED_CAMERA_CUTOVER_PAIRS");
        checkpoint(report);
        return summary;
    }

    private JSONObject runProgrammeAvPhase(JSONObject report,Surface surface,String videoCodec,boolean rustFirst,
                                           long cutoverUs)throws Exception{
        String audioCodec=getIntent().getStringExtra("audioCodec");
        long offset=getIntent().getLongExtra("programmeOffsetUs",Long.MIN_VALUE);
        JSONObject summary=new JSONObject().put("scope","IDENTICAL_AUTHORIZED_CLEAR_AV_AUDIO_CLOCK_AND_CODEC_RELEASE");
        report.put("programmeAv",summary);
        String availability=getIntent().getStringExtra("audioDisposition");
        if(!"AVAILABLE".equals(availability)||audioCodec==null||offset==Long.MIN_VALUE||!programmeRaw.isFile()){
            summary.put("result","UNAVAILABLE").put("reason",availability==null?"PROGRAMME_CAPTURE_UNAVAILABLE":availability);
            checkpoint(report);
            return summary;
        }
        phase("Preparing synchronized programme video and audio",18000);
        PlanA25ProgrammeAv.Fixture sample=null;
        if(cutoverUs>=0&&switchNormalized.isFile()){
            try {
                String cameraVideoSha=sha(switchNormalized);
                if(!cameraVideoSha.equals(report.getJSONObject("cameraCutover").optString("sha256")))
                    throw new IOException("The camera sample changed before programme capture");
                sample=PlanA25ProgrammeAv.mux(switchNormalized,programmeRaw,programmeAv,offset);
                if(sample.videoEndUs()<=cutoverUs)throw new IOException("Missing replacement camera coverage");
                summary.put("cameraVideoSha256",cameraVideoSha);
            } catch(Exception rejected) {
                sample=null;
                programmeAv.delete();
                cutoverUs=-1;
                summary.put("cameraCutoverUnavailableReason","COMBINED_PROGRAMME_CLOCK_OR_COVERAGE_UNAVAILABLE")
                    .put("cameraCutoverFixtureFailure",fixtureFailure(rejected));
            }
        }else cutoverUs=-1;
        try { if(sample==null)sample=PlanA25ProgrammeAv.mux(normalized,programmeRaw,programmeAv,offset); }
        catch(Exception rejected){
            summary.put("result","UNAVAILABLE").put("reason","MATCHED_PROGRAMME_CLOCK_OR_COVERAGE_UNAVAILABLE")
                .put("fixtureFailure",fixtureFailure(rejected));
            checkpoint(report);
            return summary;
        }
        JSONArray arms=new JSONArray(), pairs=new JSONArray();
        JSONObject network=new JSONObject().put("scope","PRIVATE_HTTP_SAME_PROGRAMME_AV_WITH_600_MS_SEND_PAUSE");
        summary.put("result","IN_PROGRESS").put("audioStartsUs",sample.audioStartsUs())
            .put("videoEndUs",sample.videoEndUs()).put("audioEndsUs",sample.audioEndsUs())
            .put("frames",sample.frames()).put("sha256",sha(programmeAv)).put("physicalPresentation","UNVERIFIED")
            .put("cameraCutoverUs",cutoverUs>=0?cutoverUs:JSONObject.NULL)
            .put("arms",arms).put("pairs",pairs).put("http",network);
        boolean matched=programmeAvPairs(report,surface,videoCodec,audioCodec,rustFirst,sample.frames(),cutoverUs,arms,pairs,false,0);
        JSONArray httpArms=new JSONArray(), httpPairs=new JSONArray();
        network.put("arms",httpArms).put("pairs",httpPairs).put("result","IN_PROGRESS");
        boolean streamed=programmeAvPairs(report,surface,videoCodec,audioCodec,!rustFirst,sample.frames(),cutoverUs,httpArms,httpPairs,true,0);
        network.put("result",streamed?"MATCHED_SCREEN_ONLY":"UNVERIFIED");
        long windowUs=Math.min(6_000_000L,sample.videoEndUs());
        boolean eligible=windowUs>=2_000_000L;
        JSONArray seeks=new JSONArray(), seekPairs=new JSONArray();
        summary.put("requestedCodec",videoCodec).put("requestedAudioCodec",audioCodec)
            .put("seekWindowUs",windowUs).put("seekArms",seeks).put("seekPairs",seekPairs)
            .put("seekScope","CLEAR_LOCAL_AV_SINK_AND_VIDEO_SUBMISSION")
            .put("seekAvailability",eligible?"ELIGIBLE":"SHORTER_THAN_TWO_SECONDS");
        boolean rebased=eligible&&programmeAvPairs(report,surface,videoCodec,audioCodec,rustFirst,sample.frames(),-1,
            seeks,seekPairs,false,windowUs);
        summary.put("seekMatched",rebased);
        JSONArray remoteArms=new JSONArray(),remotePairs=new JSONArray();
        JSONObject remote=new JSONObject().put("scope","SAME_AV_FIXTURE_SUPERSEDED_HTTP_SEEKS")
            .put("sha256",summary.getString("sha256")).put("seekArms",remoteArms).put("seekPairs",remotePairs)
            .put("result",eligible?"IN_PROGRESS":"UNAVAILABLE");
        summary.put("httpSeek",remote);
        boolean remoteMatch=eligible && programmeAvPairs(report,surface,videoCodec,audioCodec,!rustFirst,
            sample.frames(),-1,remoteArms,remotePairs,true,windowUs) && sha(programmeAv).equals(remote.getString("sha256"));
        remote.put("seekMatched",remoteMatch);
        if(eligible)remote.put("result",remoteMatch?"MATCHED_SCREEN_ONLY":"UNVERIFIED");
        programmeAv.delete();
        summary.put("result",matched&&streamed&&rebased&&remoteMatch?"MATCHED_PROGRAMME_AV_SCREEN":"UNVERIFIED_PROGRAMME_AV_PAIRS");
        summary.put("cameraCutoverWithProgramme",cutoverUs<0?"UNAVAILABLE":
            PlanA25PlayerComparison.cameraWithProgramme(report.getJSONObject("cameraCutover"),summary)
                ?"MATCHED_SCREEN_ONLY":"UNVERIFIED");
        checkpoint(report);
        return summary;
    }

    private static String fixtureFailure(Exception failure) {
        return DiagnosticRedaction.INSTANCE.redact(String.valueOf(failure.getMessage())).replace('\n',' ').trim();
    }

    private boolean programmeAvPairs(JSONObject report,Surface surface,String videoCodec,String audioCodec,boolean rustFirst,
                                     int frames,long cutoverUs,JSONArray arms,JSONArray pairs,boolean streaming,long seekWindowUs)throws Exception{
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        boolean matched=true;
        for(int i=0;i<order.length;i++){
            phase((seekWindowUs>0?"Synchronized A/V seek arm ":streaming?"HTTP programme A/V arm ":"Synchronized programme A/V arm ")+(i+1)+"/"+order.length,35000);
            checkpoint(report);
            boolean rust=order[i];
            boolean remoteSeek=streaming&&seekWindowUs>0;
            try(PlanA25LoopbackOrigin origin=streaming?new PlanA25LoopbackOrigin(programmeAv,false,0,
                remoteSeek?PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT:PlanA25LoopbackOrigin.FaultMode.BYTE):null){
                JSONObject row=programmeAvArm(surface,videoCodec,audioCodec,rust,frames,cutoverUs,origin,seekWindowUs);
                if(remoteSeek){
                    row.put("sampleSha256",report.getJSONObject("programmeAv").getString("sha256"));
                    if(!"BEFORE_FIRST_TEXTURE".equals(row.optString("httpPausePlacement")) ||
                        !row.optBoolean("httpInterruptionReached") || row.optLong("httpInterruptionAtBytes",-1)!=0 ||
                        row.optLong("httpBytes")<=0 || row.optLong("httpOriginErrors",-1)!=0)
                        row.put("result","UNVERIFIED").put("reason","STREAMED_SEEK_STARTUP_UNVERIFIED");
                }
                arms.put(row);
            }
            if(i%2==1){
                JSONObject first=arms.getJSONObject(i-1), second=arms.getJSONObject(i);
                String reason=PlanA25PlayerComparison.audioRejection(rust?first:second,rust?second:first);
                matched&=reason==null;
                pairs.put(new JSONObject().put("firstEngine",first.getString("arm"))
                    .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                    .put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        return matched;
    }

    private JSONObject programmeAvArm(Surface surface,String videoCodec,String audioCodec,boolean rust,int frames,
                                       long cutoverUs,PlanA25LoopbackOrigin origin,long seekWindowUs)throws Exception{
        ProgrammeSeekTrace seek=seekWindowUs>0?new ProgrammeSeekTrace(seekWindowUs,true):null;
        if(finished.get())throw new InterruptedException("Comparison stopped");
        Thread.sleep(300);
        armThermal=thermal();
        thermalChanged=false;
        long cpu=android.os.Process.getElapsedCpuTime();
        Observation observation=new Observation();
        if (seek!=null) observation.seekTrace=seek.textures;
        current=observation;
        JSONObject row;
        long[] cutReceipt={-1,-1,-1,-1};
        String loopbackUrl=origin==null?null:origin.getUrl();
        String rustSource="RUST_CUSTOM_RANGE_SOURCE";
        try{
            if(rust){
                long[] r;
                try(PlanA25RustStream proxy=openRustStream(origin,programmeAv.length())){
                    if(proxy!=null){
                        rustSource="RUST_SEEKABLE_HTTP_DESCRIPTOR";
                        r=nativeProgrammeAvV3(proxy.fd(),programmeAv.length(),surface,videoCodec,audioCodec,cutoverUs,null,events.getAbsolutePath(),seekWindowUs,true);
                    }else try(android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(
                        programmeAv,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){
                        r=nativeProgrammeAvV3(fd.getFd(),programmeAv.length(),surface,videoCodec,audioCodec,cutoverUs,loopbackUrl,events.getAbsolutePath(),seekWindowUs,origin!=null);
                    }
                }
                if(r==null||r.length!=22||r[0]==-19||r[0]==-16||r[0]==-22)
                    throw new IOException("Native A/V retirement or receipt unconfirmed");
                if(seek!=null)seek.nativeReceipt(r);
                else System.arraycopy(r,12,cutReceipt,0,4);
                row=new JSONObject().put("nativeStatus",r[0]).put("codecActual",r[0]==0?videoCodec:JSONObject.NULL)
                    .put("audioCodecActual",r[0]==0?audioCodec:JSONObject.NULL).put("decodedFrames",r[2])
                    .put("clockedFrames",r[3]).put("worstVideoToAudioSkewUs",r[4]).put("sinkFramesWritten",r[5])
                    .put("sinkFramesPresented",r[6]).put("sampleRate",r[7]).put("channels",r[8]).put("sinkXruns",r[9])
                    .put("sinkUnderruns",r[9])
                    .put("firstSinkProgressMs",r[10]).put("ended",r[0]==0&&r[5]==r[6]&&r[9]>=0)
                    .put("pcmSink",r[0]==0).put("videoDecoderInitializations",r[20])
                    .put("audioDecoderInitializations",r[21]).put("syncEvidence","AAUDIO_CLOCK_AND_VIDEO_RELEASE");
            }else row=PlanA25ProgrammeAv.media3(this,surface,loopbackUrl==null?android.net.Uri.fromFile(programmeAv):android.net.Uri.parse(loopbackUrl),
                videoCodec,audioCodec,observation.start,cutoverUs,cutReceipt,seek);
        }finally{current=null;}
        boolean valid=row.optBoolean("ended")&&row.optBoolean("pcmSink")&&videoCodec.equals(row.optString("codecActual"))&&
            audioCodec.equals(row.optString("audioCodecActual"))&&row.optInt("videoDecoderInitializations")==1&&
            row.optInt("audioDecoderInitializations")==1&&observation.frames*10>=frames*8&&
            row.optLong("sinkUnderruns",-1)==0&&
            PlanA25PlayerComparison.avClockObserved(frames,row.optLong("decodedFrames"),row.optLong("clockedFrames"),
                row.optLong("worstVideoToAudioSkewUs",-1),row.optLong("firstSinkProgressMs",-1));
        if(seek!=null){
            JSONArray steps=seek.report();
            String issue=seek.verifyTextures(rust,steps);
            valid&=issue==null;
            row.put("seekSteps",steps).put("avRebased",seek.complete())
                .put("textureClock",rust?"BUFFER_PTS_NS":"MEDIA3_RELEASE_NS")
                .put("seekTextureResult",issue==null?"BOTH_TARGETS_ADVANCING":issue);
        }
        if(cutoverUs>=0){
            boolean cutoverObserved=PlanA25PlayerComparison.cutoverObserved(cutoverUs,cutReceipt);
            valid&=cutoverObserved;
            row.put("cameraCutoverObserved",cutoverObserved).put("lastOldCameraPtsUs",cutReceipt[0])
                .put("firstNewCameraPtsUs",cutReceipt[1]).put("releaseRequestGapUs",cutReceipt[2])
                .put("firstNewCameraReleaseRequestMs",cutReceipt[3]);
        }
        if(origin!=null){
            long pause=origin.getGapAtNs();
            String timing=pause==0?"NOT_INJECTED":observation.firstTextureNs==0?"NO_TEXTURE_OBSERVED":
                pause<observation.firstTextureNs?"BEFORE_FIRST_TEXTURE":
                pause>observation.lastTextureNs?"AFTER_LAST_TEXTURE":"DURING_TEXTURE_OUTPUT";
            valid&=pause!=0&&origin.getRequestCount()>0&&origin.getFailureCount()==0;
            transportEvidence(row,origin).put("httpSource",rust?rustSource:"MEDIA3_HTTP")
                .put("httpRequests",origin.getRequestCount()).put("httpServedBytes",origin.getServedBytes())
                .put("httpPauseAtBytes",origin.getGapAtBytes()).put("httpPausePlacement",timing);
        }
        long elapsed=SystemClock.elapsedRealtime()-observation.start;
        long cpuMs=android.os.Process.getElapsedCpuTime()-cpu;
        return row.put("result",valid?"OBSERVED":"UNVERIFIED").put("arm",rust?"RUST_NDK":"MEDIA3")
            .put("elapsedMs",elapsed).put("processCpuMs",cpuMs)
            .put("processCpuPercent",100.0*cpuMs/Math.max(1,elapsed))
            .put("textureUpdates",observation.frames).put("firstTextureUpdateMs",observation.first)
            .put("maxTextureUpdateGapMs",observation.maxTextureUpdateGapMs)
            .put("thermalPlaybackAdaptation",policyChanges.getSnapshot().getEnabled()).put("thermalStart",armThermal).put("thermalEnd",thermal())
            .put("thermalChangedDuringArm",thermalChanged);
    }

    private JSONObject runProgrammePhase(JSONObject report,boolean rustFirst)throws Exception{
        String codec=getIntent().getStringExtra("audioCodec");
        String available=getIntent().getStringExtra("audioDisposition");
        JSONObject summary=new JSONObject().put("scope","AUTHORIZED_CLEAR_AAC_SAME_ENCODED_SAMPLE_AUDIO_ONLY");
        report.put("programmeAudio",summary);
        if(!"AVAILABLE".equals(available)||codec==null||!programmeRaw.isFile()){
            summary.put("result","UNAVAILABLE").put("reason",available==null?"NO_CAPTURE_RECEIPT":available);
            checkpoint(report);
            return summary;
        }
        NormalizedSample sample;
        phase("Preparing programme audio sample",10000);
        try{sample=normalizeTrack(programmeRaw,programmeNormalized,"audio/mp4a-latm",2_000_000,64_000);}
        catch(Exception error){
            summary.put("result","UNAVAILABLE").put("reason","PROGRAMME_REMUX_REJECTED");
            checkpoint(report);
            return summary;
        }finally{programmeRaw.delete();}
        JSONArray arms=new JSONArray();
        JSONArray pairs=new JSONArray();
        summary.put("durationUs",sample.durationUs()).put("encodedSamples",sample.samples())
            .put("sha256",sha(programmeNormalized)).put("requestedCodec",codec).put("arms",arms)
            .put("pairs",pairs).put("result","IN_PROGRESS").put("physicalSound","UNVERIFIED");
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        boolean qualified=true;
        for(int i=0;i<order.length;i++){
            boolean rust=order[i];
            phase("Programme audio arm "+(i+1)+"/"+order.length+" "+(rust?"Rust NDK":"Media3"),22000);
            checkpoint(report);
            arms.put(programmeArm(programmeNormalized,rust,codec,sample.durationUs(),false));
            if(i%2==1){
                JSONObject first=arms.getJSONObject(i-1);
                JSONObject second=arms.getJSONObject(i);
                JSONObject media=rust?first:second;
                JSONObject nativeArm=rust?second:first;
                String reason=PlanA25PlayerComparison.audioRejection(media,nativeArm);
                qualified&=reason==null;
                pairs.put(new JSONObject().put("firstEngine",first.getString("arm"))
                    .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED").put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        summary.put("result",qualified?"MATCHED_PROGRAMME_AUDIO_SCREEN":"UNVERIFIED_PROGRAMME_AUDIO_PAIRS");
        checkpoint(report);
        // Preserve uninterrupted controls. The rebase probe is a separate
        // balanced crossover, including two superseded requests per arm.
        JSONArray seeks=new JSONArray();
        JSONArray matches=new JSONArray();
        File seekFile=programmeNormalized;
        NormalizedSample seekSample=sample;
        if(sample.durationUs()>6_000_000L){
            phase("Preparing bounded programme audio seek sample",10000);
            try{
                seekSample=normalizeTrack(programmeNormalized,programmeSeekSample,"audio/mp4a-latm",2_000_000,64_000,5_500_000);
                seekFile=programmeSeekSample;
            }catch(Exception rejected){
                summary.put("seekFixtureFailure",fixtureFailure(rejected));
            }
        }
        boolean eligible=ProgrammeSeekTrace.eligible(seekSample.durationUs());
        summary.put("seekScope","CLEAR_LOCAL_AUDIO_ONLY").put("seekArms",seeks)
            .put("seekPairs",matches).put("seekMatched",false)
            .put("seekResult",eligible?"IN_PROGRESS":"DURATION_OUTSIDE_ONE_TO_SIX_SECONDS");
        checkpoint(report);
        if(eligible){
            String seekHash=sha(seekFile);
            summary.put("seekSample",new JSONObject().put("sha256",seekHash)
                .put("durationUs",seekSample.durationUs()).put("encodedSamples",seekSample.samples()));
            boolean matched=true;
            for(int i=0;i<order.length;i++){
                boolean rust=order[i];
                phase("Programme audio seek "+(i+1)+"/"+order.length+" "+(rust?"Rust NDK":"Media3"),22000);
                checkpoint(report);
                seeks.put(programmeArm(seekFile,rust,codec,seekSample.durationUs(),true).put("sampleSha256",seekHash));
                if(i%2==1){
                    JSONObject first=seeks.getJSONObject(i-1),second=seeks.getJSONObject(i);
                    String reason=PlanA25PlayerComparison.audioRejection(rust?first:second,rust?second:first);
                    matched&=reason==null;
                    matches.put(new JSONObject().put("firstEngine",first.getString("arm"))
                        .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                        .put("reason",reason==null?JSONObject.NULL:reason));
                }
                checkpoint(report);
            }
            summary.put("seekMatched",matched).put("seekResult",matched?"MATCHED_AUDIO_SEEK_SCREEN":"UNVERIFIED");
            checkpoint(report);
        }
        return summary;
    }

    private JSONObject programmeArm(File sample,boolean rust,String codec,long durationUs,boolean rebase)throws Exception{
        ProgrammeSeekTrace seek=rebase?new ProgrammeSeekTrace(durationUs):null;
        if(finished.get())throw new InterruptedException("Comparison stopped");
        Thread.sleep(300);
        armThermal=thermal();
        thermalChanged=false;
        long cpu=android.os.Process.getElapsedCpuTime();
        long start=SystemClock.elapsedRealtime();
        current=new Observation();
        JSONObject row;
        try{
            if(rust){
                long[] value;
                try(android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(
                    sample,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){
                    value=rebase?nativeProgrammeSeek(fd.getFd(),sample.length(),codec,events.getAbsolutePath(),durationUs):
                        nativeProgrammeAudio(fd.getFd(),sample.length(),codec,events.getAbsolutePath());
                }
                if(value==null||value.length!=(rebase?13:9)||value[0]==-19)
                    throw new IOException("Native programme retirement or receipt unconfirmed");
                if(seek!=null)seek.nativeReceipt(value);
                boolean played=value[0]==0&&value[value.length-1]==1&&value[1]>0&&value[2]==value[1]&&value[3]>0&&value[4]>0&&value[5]>=0&&value[6]>=0&&
                    value[7]>=durationUs-100_000;
                row=new JSONObject().put("result",played?"OBSERVED":"UNVERIFIED").put("nativeStatus",value[0])
                    .put("codecActual",value[0]==0?codec:JSONObject.NULL).put("sampleRate",value[3]).put("channels",value[4])
                    .put("sinkFramesWritten",value[1]).put("sinkFramesPresented",value[2]).put("sinkXruns",value[5])
                    .put("firstSinkProgressMs",value[6]).put("lastDecodedPtsUs",value[7])
                    .put("audioDecoderInitializations",value[value.length-1])
                    .put("sinkEvidence","AAUDIO_MONOTONIC_TIMESTAMP");
            }else row=media3Programme(sample,codec,durationUs,start,seek);
        }catch(PlaybackException error){
            row=new JSONObject().put("result","UNVERIFIED").put("reason",error.getErrorCodeName());
        }finally{current=null;}
        if(seek!=null){
            row.put("seekSteps",seek.report()).put("sinkRebased",seek.complete())
                .put("measuredFrameScope","LAST_SINK_EPOCH").put("underrunScope","ALL_EPOCHS");
            if(!seek.complete()||row.optLong(rust?"sinkXruns":"sinkUnderruns",-1)!=0){
                row.put("result","UNVERIFIED");
                if(row.isNull("reason"))row.put("reason",seek.complete()?"SINK_UNDERRUN":"AUDIO_REBASE_UNVERIFIED");
            }
        }
        return row.put("arm",rust?"RUST_NDK":"MEDIA3").put("elapsedMs",SystemClock.elapsedRealtime()-start)
            .put("processCpuMs",android.os.Process.getElapsedCpuTime()-cpu).put("thermalPlaybackAdaptation",policyChanges.getSnapshot().getEnabled()).put("thermalStart",armThermal)
            .put("thermalEnd",thermal()).put("thermalChangedDuringArm",thermalChanged);
    }

    private JSONObject media3Programme(File sample,String codec,long durationUs,long startedAt,ProgrammeSeekTrace seek)throws Exception{
        CountDownLatch ended=new CountDownLatch(1);
        class Evidence {
            String actual="";
            long advancing=-1, underruns;
            int rate, channels, starts;
            boolean pcmSink;
            PlaybackException failure;
        }
        Evidence evidence=new Evidence();
        ExoPlayer player=onMain(()->{
            DefaultRenderersFactory factory=new DefaultRenderersFactory(this){
                @Override protected AudioSink buildAudioSink(android.content.Context context,boolean floating,boolean params){
                    AudioSink sink=super.buildAudioSink(context,floating,params);
                    if(sink==null||seek==null)return sink;
                    return new ForwardingAudioSink(sink){
                        private long offset=androidx.media3.common.C.TIME_UNSET;
                        @Override public void setOutputStreamOffsetUs(long us){
                            super.setOutputStreamOffsetUs(us);
                            offset=us;
                        }
                        @Override public void flush(){super.flush();seek.flush();}
                        @Override public boolean handleBuffer(ByteBuffer bytes,long pts,int count)
                            throws AudioSink.InitializationException,AudioSink.WriteException{
                            int before=bytes.position();
                            boolean accepted=super.handleBuffer(bytes,pts,count);
                            if(bytes.position()>before)seek.accepted(PlanA25PlayerComparison.audioStreamUs(pts,offset));
                            return accepted;
                        }
                        @Override public long getCurrentPositionUs(boolean ended){
                            long clock=super.getCurrentPositionUs(ended);
                            seek.position(PlanA25PlayerComparison.audioStreamUs(clock,offset),SystemClock.elapsedRealtime());
                            return clock;
                        }
                    };
                }
            }.setMediaCodecSelector((mime,secure,tunnel)->{
                if(secure||tunnel||!"audio/mp4a-latm".equals(mime))return java.util.Collections.emptyList();
                ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> matches=new ArrayList<>();
                for(var info:MediaCodecSelector.DEFAULT.getDecoderInfos(mime,false,false))
                    if(info.name.equals(codec))matches.add(info);
                return matches;
            });
            ExoPlayer p=new ExoPlayer.Builder(this,factory).build();
            try{
                p.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener(){
                    public void onAudioDecoderInitialized(EventTime t,String name,long at,long duration){evidence.actual=name;evidence.starts++;}
                    public void onAudioInputFormatChanged(EventTime t,androidx.media3.common.Format format,
                        androidx.media3.exoplayer.DecoderReuseEvaluation reuse){
                        evidence.rate=format.sampleRate;
                        evidence.channels=format.channelCount;
                    }
                    public void onAudioTrackInitialized(EventTime t,androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig config){
                        evidence.pcmSink=config.encoding==androidx.media3.common.C.ENCODING_PCM_16BIT&&
                            !config.offload&&!config.tunneling;
                    }
                    public void onAudioPositionAdvancing(EventTime t,long audioStart){
                        if(evidence.advancing<0)evidence.advancing=t.realtimeMs-startedAt;
                    }
                    public void onAudioUnderrun(EventTime t,int size,long bufferMs,long elapsedMs){evidence.underruns++;}
                });
                p.addListener(new Player.Listener(){
                    public void onPlaybackStateChanged(int state){if(state==Player.STATE_ENDED)ended.countDown();}
                    public void onPlayerError(PlaybackException error){evidence.failure=error;ended.countDown();}
                });
                p.setMediaItem(MediaItem.fromUri(android.net.Uri.fromFile(sample)));
                p.prepare();
                p.play();
                return p;
            }catch(RuntimeException error){p.release();throw error;}
        });
        try{
            long stopAt=SystemClock.elapsedRealtime()+17_000;
            while(seek!=null&&!seek.complete()&&SystemClock.elapsedRealtime()<stopAt&&!ended.await(15,TimeUnit.MILLISECONDS)){
                if(finished.get())throw new InterruptedException("Audio seek comparison stopped");
                onMain(()->{
                    long target=seek.dispatch(SystemClock.elapsedRealtime());
                    if(target>=0 && player.getPlaybackState()!=Player.STATE_ENDED){
                        player.seekTo(seek.obsolete()/1000);
                        player.seekTo(target/1000);
                    }
                    return null;
                });
            }
            boolean finishedArm=ended.await(Math.max(0,stopAt-SystemClock.elapsedRealtime()),TimeUnit.MILLISECONDS);
            return onMain(()->{
                if(evidence.failure!=null)return new JSONObject().put("result","UNVERIFIED")
                    .put("reason",evidence.failure.getErrorCodeName());
                long position=player.getCurrentPosition();
                boolean observed=finishedArm&&evidence.starts==1&&player.getPlaybackState()==Player.STATE_ENDED&&
                    position*1000L>=durationUs-100_000L&&evidence.advancing>=0&&evidence.pcmSink&&codec.equals(evidence.actual);
                return new JSONObject().put("result",observed?"OBSERVED":"UNVERIFIED")
                    .put("reason",finishedArm?JSONObject.NULL:"PROGRAMME_PLAYBACK_TIMEOUT")
                    .put("audioDecoderInitializations",evidence.starts)
                    .put("codecActual",evidence.actual).put("sampleRate",evidence.rate).put("channels",evidence.channels)
                    .put("firstSinkProgressMs",evidence.advancing).put("sinkUnderruns",evidence.underruns)
                    .put("endedPositionMs",position).put("sinkEvidence","MEDIA3_AUDIO_TRACK_POSITION_EVENT");
            });
        }finally{onMain(()->{player.release();return null;});}
    }

    private JSONArray runHttpPhase(JSONObject report,Surface surface,String codec,int count,boolean rustFirst,boolean disconnect)throws Exception{
        return runHttpPhase(report,surface,codec,count,rustFirst,disconnect,PlanA25LoopbackOrigin.FaultMode.BYTE);
    }

    private JSONArray runHttpPhase(JSONObject report,Surface surface,String codec,int count,boolean rustFirst,
                                   boolean disconnect,PlanA25LoopbackOrigin.FaultMode mode)throws Exception{
        boolean moving=mode==PlanA25LoopbackOrigin.FaultMode.DURING_OUTPUT;
        String key=moving?"httpMoving":mode==PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT?
            "httpStartup":disconnect?"httpRecovery":"http";
        // Pace both moving trials equally. Never block an extractor on a frame
        // it may need more data to produce. A missed injection fails closed.
        ReplayBufferWindow.Index clip=null;
        if(moving) {
            try { clip=ReplayBufferWindow.inspect(normalized,count); }
            catch(IOException | RuntimeException unavailable) {
                report.put("httpMovingClientIndex","UNAVAILABLE");
            }
        }
        // Pace the fixed-offset controls too. Without a rate limit Media3
        // can consume the midpoint before its first texture, while the NDK
        // reaches the same byte during motion. Keep the phase checks strict.
        long pace=(moving || mode==PlanA25LoopbackOrigin.FaultMode.BYTE)
            ? Math.max(1_000_000L,normalized.length()*12_000_000L/Math.max(1,sampleDurationUs)):0;
        JSONArray rows=new JSONArray();
        report.put(key+"Arms",rows).put(key+"Scope",disconnect?
            "LOOPBACK_PROGRESSIVE_CLEAR_VIDEO_TRUNCATED_RESPONSE_AND_RETRY":
            "LOOPBACK_PROGRESSIVE_CLEAR_VIDEO_RANGE_WITH_600_MS_SEND_PAUSE");
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        JSONArray pairs=new JSONArray();
        for(int i=0;i<order.length;i++){
            boolean rust=order[i];
            phase((disconnect?"HTTP recovery arm ":"HTTP arm ")+(i+1)+"/"+order.length+" "+(rust?"Rust NDK":"Media3"),35000);
            report.put("activeHttpPhase",key);
            checkpoint(report);
            try(PlanA25LoopbackOrigin origin=new PlanA25LoopbackOrigin(normalized,disconnect,pace,mode)){
                if(clip!=null)origin.setUpstream(new ReplayBufferWindow(clip));
                rows.put(runArm(surface,codec,rust,count,false,origin));
            }
            pairs=pairedRows(rows,false,false);
            report.put(key+"Pairs",pairs);
            checkpoint(report);
        }
        return pairs;
    }

    private void runRenditionPhase(JSONObject report,Surface surface,String codec,int firstFrames,boolean rustFirst)throws Exception{
        int from=getIntent().getIntExtra("firstRenditionHeight",0);
        int to=getIntent().getIntExtra("renditionHeight",0);
        JSONObject summary=new JSONObject().put("scope","AUTHORIZED_ADJACENT_REPLAY_GROUPS_FORCED_RENDITION_REOPEN")
            .put("fromSourceHeight",from).put("toSourceHeight",to).put("physicalPresentation","UNVERIFIED");
        int[] heights = getIntent().getIntArrayExtra("sourceHeights");
        if (heights != null) summary.put("originalSourceHeights",new JSONArray(heights));
        report.put("renditionChange",summary);
        if(from<=0||to<=0||from==to||!renditionRaw.isFile()){
            summary.put("result","UNAVAILABLE").put("reason","NO_ALIGNED_AUTHORIZED_ALTERNATE_RENDITION");
            checkpoint(report);
            return;
        }
        phase("Preparing matched alternate rendition",18000);
        int alternateFrames;
        try{alternateFrames=normalizeTrack(renditionRaw,renditionNormalized,"video/hevc",ReplayProbeWindow.GROUP_BYTES,8_000_000).samples();}
        catch(Exception rejected){
            summary.put("result","UNAVAILABLE").put("reason","ALTERNATE_RENDITION_REMUX_REJECTED");
            checkpoint(report);
            return;
        }finally{renditionRaw.delete();}
        JSONArray rows=new JSONArray(),pairs=new JSONArray();
        summary.put("result","IN_PROGRESS").put("alternateSha256",sha(renditionNormalized)).put("arms",rows).put("pairs",pairs);
        boolean qualified=true;
        boolean[] order=PlanA25PlayerComparison.order(!rustFirst,2);
        for(int i=0;i<order.length;i++){
            boolean rust=order[i];
            phase("Rendition change arm "+(i+1)+"/"+order.length,55000);
            JSONObject arm=new JSONObject().put("arm",rust?"RUST_NDK":"MEDIA3").put("result","IN_PROGRESS");
            rows.put(arm);
            checkpoint(report);
            JSONObject initial=runArm(surface,codec,rust,firstFrames,false,null);
            arm.put("initial",initial);
            checkpoint(report);
            JSONObject alternate=runArm(surface,codec,rust,alternateFrames,false,null,renditionNormalized,-1,false);
            long gap=alternate.optLong("firstTextureElapsedMs",-1)-initial.optLong("lastTextureElapsedMs",-1);
            boolean valid=PlanA25PlayerComparison.rejection(initial,alternate)==null&&
                initial.optLong("lastTextureElapsedMs",-1)>=0&&alternate.optLong("firstTextureElapsedMs",-1)>=0&&gap>=0;
            arm.put("alternate",alternate).put("result",valid?"OBSERVED":"UNVERIFIED")
                .put("pictureGapMs",valid?gap:JSONObject.NULL).put("codecActual",initial.optString("codecActual"))
                .put("elapsedMs",initial.optLong("elapsedMs")+alternate.optLong("elapsedMs"))
                .put("processCpuMs",initial.optLong("processCpuMs")+alternate.optLong("processCpuMs"))
                .put("thermalPlaybackAdaptation",policyChanges.getSnapshot().getEnabled()).put("thermalStart",initial.optInt("thermalStart",-1)).put("thermalEnd",alternate.optInt("thermalEnd",-1))
                .put("thermalChangedDuringArm",initial.optBoolean("thermalChangedDuringArm")||alternate.optBoolean("thermalChangedDuringArm"));
            if(i%2==1){
                JSONObject first=rows.getJSONObject(i-1),second=rows.getJSONObject(i);
                String reason=PlanA25PlayerComparison.rejection(rust?first:second,rust?second:first);
                qualified&=reason==null;
                pairs.put(new JSONObject().put("firstEngine",first.getString("arm"))
                    .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                    .put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        summary.put("result",qualified?"MATCHED_FORCED_RENDITION_SCREEN":"UNVERIFIED_RENDITION_PAIRS");
        renditionNormalized.delete();
        checkpoint(report);
    }

    private record AdaptiveClip(File file,int frames,long durationUs) {
        long demandBps(){return file.length()*8_000_000L/durationUs;}
    }

    private JSONObject runAdaptivePhase(JSONObject report,Surface surface,String codec,boolean rustFirst)throws Exception{
        int firstHeight=getIntent().getIntExtra("firstRenditionHeight",0);
        int alternateHeight=getIntent().getIntExtra("renditionHeight",0);
        JSONObject result=new JSONObject().put("scope","AUTHORIZED_ALIGNED_REPLAY_GROUPS_PACED_HTTP_COMMON_RUST_POLICY")
            .put("decoderTransitions","SEQUENTIAL_VIDEO_REOPEN").put("physicalPresentation","UNVERIFIED")
            .put("lowerSourceHeight",Math.min(firstHeight,alternateHeight)).put("higherSourceHeight",Math.max(firstHeight,alternateHeight));
        String capture=getIntent().getStringExtra("adaptiveCapture");
        if(capture!=null)result.put("capture",new JSONObject(capture));
        report.put("adaptiveRendition",result);
        result.put("decoderLifecycle","REOPEN_PER_GROUP").put("continuousAdaptation",false);
        AdaptiveClip[][] clips=new AdaptiveClip[2][3];
        phase("Preparing aligned adaptive rendition samples",20000);
        try {
            for(int variant=0;variant<2;variant++)for(int group=0;group<3;group++){
                String base=(variant==0?"low-":"high-")+group;
                File rawClip=new File(adaptiveDirectory,base+".fmp4");
                File normalizedClip=new File(adaptiveDirectory,base+".mp4");
                if(!rawClip.isFile())throw new IOException("Missing aligned group "+base);
                NormalizedSample sample=normalizeTrack(rawClip,normalizedClip,"video/hevc",ADAPTIVE_GROUP_LIMIT_BYTES,8_000_000);
                rawClip.delete();
                if(sample.durationUs()<500_000||sample.durationUs()>6_000_000)throw new IOException("Adaptive sample duration outside budget");
                clips[variant][group]=new AdaptiveClip(normalizedClip,sample.samples(),sample.durationUs());
            }
            for(int group=0;group<3;group++){
                AdaptiveClip low=clips[0][group],high=clips[1][group];
                if (low.frames()!=high.frames()||Math.abs(low.durationUs()-high.durationUs())>1_000||low.demandBps()>=high.demandBps())
                    throw new IOException("Group "+group+" has unmatched cadence or byte demand");
            }
        } catch(IOException|RuntimeException rejected) {
            result.put("result","UNAVAILABLE").put("reason","NO_COMPLETE_ALIGNED_ADAPTIVE_REPLAY_LADDER")
                .put("fixtureFailure",fixtureFailure(rejected));
            checkpoint(report);
            return result;
        }
        long slow=Math.min(clips[1][0].demandBps(),clips[1][1].demandBps());
        if(clips[1][0].file().length()*8_000_000L/slow>10_000_000L){
            result.put("result","UNAVAILABLE").put("reason","ALIGNED_GROUPS_EXCEED_PACED_READ_BUDGET");
            checkpoint(report);
            return result;
        }
        long fast=Math.max(clips[1][1].demandBps(),clips[1][2].demandBps())*4L;
        JSONArray arms=new JSONArray(),pairs=new JSONArray();
        result.put("result","IN_PROGRESS").put("arms",arms).put("pairs",pairs)
            .put("pacingBps",new JSONArray().put(slow).put(fast));
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        boolean qualified=true;
        for(int i=0;i<order.length;i++){
            boolean rust=order[i],high=true;
            long elapsed=0,cpu=0,lastTexture=-1,estimate=0;
            int thermalFirst=thermal();
            boolean valid=true,drift=false;
            JSONArray groups=new JSONArray();
            JSONObject arm=new JSONObject().put("arm",rust?"RUST_NDK":"MEDIA3").put("result","IN_PROGRESS").put("groups",groups);
            arms.put(arm);
            for(int group=0;group<3;group++){
                if(group>0)high=nativeHigherRendition(estimate,clips[1][group].demandBps(),high);
                AdaptiveClip clip=clips[high?1:0][group];
                phase("Adaptive HTTP arm "+(i+1)+"/"+order.length+" group "+(group+1)+"/3",35000);
                checkpoint(report);
                try(PlanA25LoopbackOrigin origin=new PlanA25LoopbackOrigin(clip.file(),false,group==0?slow:fast)){
                    JSONObject row=runArm(surface,codec,rust,clip.frames(),false,origin,clip.file(),-1,false);
                    long first=row.optLong("firstTextureElapsedMs",-1);
                    row.put("group",group).put("selectedRendition",high?"HIGH":"LOW").put("selectionEstimateBps",estimate)
                        .put("selectedDemandBps",clip.demandBps()).put("higherRenditionDemandBps",clips[1][group].demandBps())
                        .put("previousTextureToCurrentMs",lastTexture>=0&&first>=lastTexture?first-lastTexture:JSONObject.NULL);
                    estimate=origin.getMeasuredBandwidthBps();
                    lastTexture=row.optLong("lastTextureElapsedMs",-1);
                    elapsed+=row.optLong("elapsedMs");cpu+=row.optLong("processCpuMs");
                    drift|=row.optBoolean("thermalChangedDuringArm")||row.optInt("thermalStart",-1)!=thermalFirst||row.optInt("thermalEnd",-1)!=thermalFirst;
                    valid&="OBSERVED".equals(row.optString("result"))&&high==(group!=1)&&estimate>0;
                    groups.put(row);
                }
                checkpoint(report);
            }
            arm.put("result",valid?"OBSERVED":"UNVERIFIED").put("codecActual",codec).put("elapsedMs",elapsed)
                .put("processCpuMs",cpu).put("thermalPlaybackAdaptation",policyChanges.getSnapshot().getEnabled()).put("thermalStart",thermalFirst).put("thermalEnd",thermal()).put("thermalChangedDuringArm",drift);
            if(i%2==1){
                JSONObject first=arms.getJSONObject(i-1),second=arms.getJSONObject(i);
                String reason=PlanA25PlayerComparison.rejection(rust?first:second,rust?second:first);
                qualified&=reason==null;
                pairs.put(new JSONObject().put("firstEngine",first.getString("arm"))
                    .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                    .put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        result.put("result",qualified?"MATCHED_ADAPTIVE_REPLAY_SCREEN":"UNVERIFIED_ADAPTIVE_REPLAY_PAIRS");
        JSONObject continuous = new JSONObject().put("scope","LOCAL_IN_BAND_HEVC_HIGH_LOW_HIGH_ONE_CODEC")
            .put("result","IN_PROGRESS");
        result.put("continuousDecoder",continuous);
        runContinuousResize(report,continuous,clips,surface,codec,!rustFirst);
        result.put("continuousAdaptation","MATCHED_SCREEN_ONLY".equals(continuous.optString("result")));
        checkpoint(report);
        return result;
    }

    /** The paced screen measures transfer policy. This independent screen
     * changes parameters on the same decoder and checks its actual output. */
    private void runContinuousResize(JSONObject report,JSONObject result,AdaptiveClip[][] clips,Surface surface,
                                     String codec,boolean rustFirst)throws Exception {
        phase("Preparing continuous high-low-high replay",20000);
        File file = new File(adaptiveDirectory,"continuous.mp4");
        int[] expected = new int[3];
        int frames=0;
        long time=0;
        try {
            ByteBuffer buffer=ByteBuffer.allocateDirect(8_000_000);
            MediaMuxer mux=new MediaMuxer(file.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int track=-1;
                for(int i=0;i<3;i++){
                    AdaptiveClip clip=clips[i==1?0:1][i];
                    MediaExtractor extractor=new MediaExtractor();
                    try {
                        extractor.setDataSource(clip.file().getAbsolutePath());
                        MediaFormat format=extractor.getTrackFormat(0);
                        if(extractor.getTrackCount()!=1 || !"video/hevc".equals(format.getString(MediaFormat.KEY_MIME))
                                || format.containsKey("drm-init-data")) throw new IOException("Unexpected resize format");
                        expected[i]=format.getInteger(MediaFormat.KEY_WIDTH);
                        ByteBuffer config=format.getByteBuffer("csd-0");
                        if(config==null || config.remaining()<8 || config.remaining()>65536 ||
                                config.duplicate().order(java.nio.ByteOrder.BIG_ENDIAN).getInt(config.position())!=1) throw new IOException("Missing Annex B parameter sets");
                        if(i==0){track=mux.addTrack(format);mux.start();}
                        extractor.selectTrack(0);
                        int written=writeCutoverSequence(extractor,mux,track,buffer,time,time+clip.durationUs(),i==0?null:config);
                        if(written!=clip.frames())throw new IOException("Incomplete resize clip");
                        frames+=written;
                        time+=clip.durationUs();
                    } finally { extractor.release(); }
                }
                mux.stop();
            } finally { mux.release(); }
            result.put("fixtureBytes",file.length()).put("fixtureDurationUs",time)
                .put("fixtureWidths",new JSONArray(expected));
            if(file.length()<=0 || file.length()>ReplayProbeWindow.SEQUENCE_BYTES)
                throw new IOException("Continuous resize exceeds the sequence byte limit");
            if(time>18_000_000)throw new IOException("Continuous resize exceeds the sequence time limit");
            if(expected[0]<=expected[1] || expected[0]!=expected[2])
                throw new IOException("Offered resize clips lack a high-low-high coded width sequence");
        } catch(IOException|RuntimeException rejected) {
            result.put("result","UNAVAILABLE").put("reason","CONTINUOUS_FIXTURE_UNSUPPORTED")
                .put("fixtureFailure",fixtureFailure(rejected));
            return;
        }
        JSONArray arms=new JSONArray(),pairs=new JSONArray();
        result.put("sha256",sha(file)).put("frames",frames).put("expectedWidths",new JSONArray(expected))
            .put("durationUs",time).put("arms",arms).put("pairs",pairs);
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        boolean valid=true;
        for(int i=0;i<order.length;i++){
            phase("Continuous decoder resize "+(i+1)+"/"+order.length,35000);
            JSONObject arm=runArm(surface,codec,order[i],frames,false,null,file,-1,true,expected);
            arms.put(arm);
            if(i%2==1){
                JSONObject first=arms.getJSONObject(i-1);
                String reason=PlanA25PlayerComparison.rejection(order[i]?first:arm,order[i]?arm:first);
                valid &= reason==null;
                pairs.put(new JSONObject().put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                    .put("reason",reason==null?JSONObject.NULL:reason));
            }
            checkpoint(report);
        }
        result.put("result",valid?"MATCHED_SCREEN_ONLY":"UNVERIFIED");
        checkpoint(report);

        // Isolate rapid seeking from uninterrupted adaptation and the original
        // within-group test. Both decoders receive this exact same local file.
        long first=clips[1][0].durationUs(), second=first+clips[0][1].durationUs();
        runRapidSeekArms(report,surface,codec,file,frames,!rustFirst,result.getString("sha256"),
            new PlanA25PlayerComparison.RapidSeek(first,second,time));
    }

    /** Rapid seek still needs two real target transitions when no resize ladder is usable. */
    private void runIndependentRapidSeek(JSONObject report,Surface surface,String codec,int count,
                                         boolean rustFirst)throws Exception {
        long duration=sampleDurationUs;
        if(duration<500_000 || duration>6_000_000 || normalized.length()*3>ReplayProbeWindow.SEQUENCE_BYTES){
            report.put("rapidSeekUnavailableReason","AUTHORIZED_GROUP_OUTSIDE_RAPID_SEEK_LIMITS");
            checkpoint(report);
            return;
        }
        phase("Preparing independent rapid seek fixture",20000);
        File file=new File(adaptiveDirectory,"rapid-seek.mp4");
        try{
            if(!adaptiveDirectory.isDirectory()&&!adaptiveDirectory.mkdirs())
                throw new IOException("Rapid seek output directory unavailable");
            MediaExtractor extractor=new MediaExtractor();
            try{
                extractor.setDataSource(normalized.getAbsolutePath());
                MediaFormat format=extractor.getTrackFormat(0);
                if(extractor.getTrackCount()!=1 || !"video/hevc".equals(format.getString(MediaFormat.KEY_MIME))
                    || format.containsKey("drm-init-data"))throw new IOException("Rapid seek requires one clear HEVC track");
                extractor.selectTrack(0);
                ByteBuffer buffer=ByteBuffer.allocateDirect(8_000_000);
                MediaMuxer mux=new MediaMuxer(file.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                try{
                    int track=mux.addTrack(format);
                    mux.start();
                    for(int group=0;group<3;group++){
                        extractor.seekTo(0,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                        if(writeCutoverSequence(extractor,mux,track,buffer,group*duration,(group+1)*duration)!=count)
                            throw new IOException("Incomplete rapid seek group");
                    }
                    mux.stop();
                }finally{mux.release();}
            }finally{extractor.release();}
            if(file.length()<=0 || file.length()>ReplayProbeWindow.SEQUENCE_BYTES)
                throw new IOException("Rapid seek sequence exceeds the byte limit");
        }catch(IOException|RuntimeException rejected){
            report.put("rapidSeekUnavailableReason",fixtureFailure(rejected));
            checkpoint(report);
            return;
        }
        String digest=sha(file);
        report.put("rapidSeekFixture",new JSONObject().put("scope","REPEATED_AUTHORIZED_CLEAR_GROUP")
            .put("sourceSha256",report.getString("sampleSha256")).put("sha256",digest)
            .put("durationUs",duration*3).put("frames",count*3));
        runRapidSeekArms(report,surface,codec,file,count*3,rustFirst,digest,
            new PlanA25PlayerComparison.RapidSeek(duration,duration*2,duration*3));
    }

    private void runRapidSeekArms(JSONObject report,Surface surface,String codec,File file,int frames,
                                  boolean rustFirst,String digest,PlanA25PlayerComparison.RapidSeek rapid)throws Exception{
        JSONArray runs=new JSONArray();
        report.put("rapidSeekArms",runs).put("rapidSeekSampleSha256",digest)
            .put("rapidSeekScope","CROSS_GROUP_SUPERSEDED_VIDEO_SUBMISSION")
            .put("rapidSeekGroupEndsUs",new JSONArray(new long[]{rapid.first(),rapid.second(),rapid.end()}));
        boolean[] burstOrder=PlanA25PlayerComparison.order(rustFirst,2);
        for(int i=0;i<burstOrder.length;i++){
            phase("Rapid cross-group seek "+(i+1)+"/"+burstOrder.length,35000);
            runs.put(runArm(surface,codec,burstOrder[i],frames,true,null,file,-1,true,null,rapid)
                .put("sampleSha256",digest));
            report.put("rapidSeekPairs",pairedRows(runs,true,false));
            checkpoint(report);
        }
        JSONArray matched=report.getJSONArray("rapidSeekPairs");
        boolean passed=matched.length()==2;
        for(int i=0;i<matched.length();i++)passed &= "MATCHED_SCREEN_ONLY".equals(matched.getJSONObject(i).optString("status"));
        report.put("rapidSeekMatched",passed);
    }

    private JSONObject runArm(Surface surface,String codec,boolean rust,int count,boolean seek,PlanA25LoopbackOrigin origin)throws Exception{
        return runArm(surface,codec,rust,count,seek,origin,normalized,-1);
    }

    private PlanA25RustStream openRustStream(PlanA25LoopbackOrigin origin,long size) {
        // Direct NDK range requests preserve the extractor's metadata offset.
        // Descriptor read-ahead can span payload still waiting for publication.
        if(origin==null || origin.getPublication()!=null)return null;
        try { return new PlanA25RustStream(this,origin.getUrl(),size,origin.getUpstream()); }
        catch(IOException unavailable) {
            android.util.Log.i("PitwallPlayerProbe","Rust seekable input unavailable before any reads; using NDK source",unavailable);
            return null;
        }
    }

    private JSONObject runArm(Surface surface,String codec,boolean rust,int count,boolean seek,
                              PlanA25LoopbackOrigin origin,File input,long cutoverUs)throws Exception{
        return runArm(surface,codec,rust,count,seek,origin,input,cutoverUs,true);
    }

    private JSONObject runArm(Surface surface,String codec,boolean rust,int count,boolean seek,
                              PlanA25LoopbackOrigin origin,File input,long cutoverUs,boolean settle)throws Exception{
        return runArm(surface,codec,rust,count,seek,origin,input,cutoverUs,settle,null);
    }

    private JSONObject runArm(Surface surface,String codec,boolean rust,int count,boolean seek,
                              PlanA25LoopbackOrigin origin,File input,long cutoverUs,boolean settle,int[] resize)throws Exception{
        return runArm(surface,codec,rust,count,seek,origin,input,cutoverUs,settle,resize,null);
    }

    private JSONObject runArm(Surface surface,String codec,boolean rust,int count,boolean seek,
                              PlanA25LoopbackOrigin origin,File input,long cutoverUs,boolean settle,int[] resize,
                              PlanA25PlayerComparison.RapidSeek rapid)throws Exception{
        long[] widths=resize==null?null:new long[4];
        if(finished.get())throw new InterruptedException("Comparison stopped");
        if(settle)Thread.sleep(300);
        long pssBefore=android.os.Debug.getPss();
        armThermal=thermal();
        thermalChanged=false;
        Observation observation=new Observation();
        observation.origin=origin;
        if (seek) observation.seekTrace=new SeekTextureTrace();
        long cpu=android.os.Process.getElapsedCpuTime();
        current=observation;
        long decoded;
        String actual;
        long firstRelease=-1;
        int rowDecoderInitializations=-1;
        long[] seekTiming={-1,-1};
        long[] seekPts={-1,-1};
        long[] cutReceipt={-1,-1,-1,-1};
        String rustSource="RUST_CUSTOM_RANGE_SOURCE";
        boolean moving=origin!=null && origin.getFaultMode()==PlanA25LoopbackOrigin.FaultMode.DURING_OUTPUT;
        DecoderQueueWindow window=!rust && (moving || seek)?new DecoderQueueWindow(observation.seekTrace):null;
        ReplayBufferWindow upstream=moving?origin.getUpstream():null;
        long[] timestamps=new long[]{-1,-1,-1,upstream==null?-1:upstream.payloadStart()};
        long lease=moving&&rust?nativeQueueWindow(0,timestamps):0;
        if (moving) {
            // Three words query progress without sealing either client's
            // delivery window. Freeze only at the actual interruption.
            long[] progress = new long[3];
            origin.setCodecProgress(() -> {
                if (!rust) return window.progressUs();
                if (lease <= 0 || nativeQueueWindow(lease, progress) != 1) return -1L;
                return progress[1] - progress[0];
            });
        }
        if(moving)origin.setQueueReader(()->{
            if(rust){
                if(lease<=0 || nativeQueueWindow(lease,timestamps)!=1)return null;
                if(upstream!=null)upstream.freezeNative(timestamps[3]);
                return java.util.Arrays.copyOf(timestamps,3);
            }
            if(upstream!=null)upstream.freeze();
            return window.snapshot();
        });
        try {
            if(rust){
                long[] nativeResult;
                try(PlanA25RustStream proxy=openRustStream(origin,input.length())){
                    if(proxy!=null){
                        rustSource="RUST_SEEKABLE_HTTP_DESCRIPTOR";
                        nativeResult=cutoverUs>=0?nativeReplayCutover(proxy.fd(),input.length(),surface,codec,events.getAbsolutePath(),cutoverUs):
                            nativePlay(proxy.fd(),input.length(),surface,codec,events.getAbsolutePath());
                    }else try(android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(input,android.os.ParcelFileDescriptor.MODE_READ_ONLY)){
                    nativeResult=rapid!=null?nativeRapidSeek(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath(),
                            rapid.first(),rapid.second(),rapid.end()):
                        resize!=null?nativeAdaptive(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath()):
                        origin!=null?nativeHttp(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath(),origin.getUrl(),cutoverUs):
                        cutoverUs>=0?nativeReplayCutover(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath(),cutoverUs):
                        seek?nativeSeek(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath(),sampleDurationUs):
                        nativePlay(fd.getFd(),input.length(),surface,codec,events.getAbsolutePath());
                    }
                }
                if(origin!=null&&nativeResult!=null&&nativeResult.length==(cutoverUs>=0?9:5)&&nativeResult[0]!=0){
                    long code=nativeResult[0];
                    String reason=code==-3?"RUST_HTTP_EXTRACTOR_OPEN_FAILED":code==-33?"RUST_HTTP_TRACK_COUNT_MISMATCH":
                        code==-27?"RUST_HTTP_RANGE_READ_FAILED":code==-32?"RUST_HTTP_FIXTURE_INCOMPLETE":"RUST_HTTP_PLAYBACK_ARM_FAILED";
                    return transportEvidence(new JSONObject().put("arm","RUST_NDK").put("result","UNVERIFIED")
                        .put("nativeStatus",code).put("reason",reason).put("httpSource",rustSource),origin);
                }
                if(nativeResult!=null&&nativeResult.length>0&&
                    (nativeResult[0]==-5||nativeResult[0]==-7||nativeResult[0]==-23||nativeResult[0]==-24)){
                    JSONObject failure=new JSONObject().put("arm","RUST_NDK").put("result","UNVERIFIED")
                        .put("nativeStatus",nativeResult[0]).put("reason","REQUESTED_CODEC_OR_FORMAT_UNAVAILABLE");
                    return origin==null?failure:transportEvidence(failure,origin);
                }
                if((resize!=null||rapid!=null)&&nativeResult!=null&&nativeResult.length==9&&nativeResult[0]!=0){
                    if(nativeResult[0]==-16 || nativeResult[0]==-22)throw new IOException("Decoder retirement unconfirmed");
                    return new JSONObject().put("arm","RUST_NDK").put("result","UNVERIFIED")
                        .put("nativeStatus",nativeResult[0]).put("reason",rapid!=null?"RAPID_SEEK_UNAVAILABLE":"ADAPTIVE_DECODE_UNAVAILABLE");
                }
                if(nativeResult==null||nativeResult.length!=(seek||cutoverUs>=0||resize!=null?9:5)||nativeResult[0]!=0)
                    throw new IOException("Rust decoder failed "+java.util.Arrays.toString(nativeResult));
                decoded=nativeResult[2];actual=codec;firstRelease=nativeResult[1];
                rowDecoderInitializations=Math.toIntExact(nativeResult[nativeResult.length-1]);
                if(resize!=null)System.arraycopy(nativeResult,4,widths,0,4);
                if(cutoverUs>=0)System.arraycopy(nativeResult,4,cutReceipt,0,4);
                if(seek){
                    System.arraycopy(nativeResult,4,seekTiming,0,2);
                    System.arraycopy(nativeResult,6,seekPts,0,2);
                }
            }else{
                JSONObject result=media3(surface,codec,seek,seekTiming,seekPts,origin!=null?origin.getUrl():null,input,cutoverUs,cutReceipt,widths,rapid,window,observation.seekTrace,upstream);
                decoded=result.getLong("decoded");actual=result.optString("actual");
                rowDecoderInitializations=result.optInt("decoderInitializations",-1);
            }
        }catch(PlaybackException error){
            JSONObject failure=new JSONObject().put("arm",rust?"RUST_NDK":"MEDIA3").put("result","UNVERIFIED")
                .put("reason",error.getErrorCodeName());
            return origin==null?failure:transportEvidence(failure,origin);
        }finally{
            current=null;
            if(moving)origin.setQueueReader(null);
            if(lease>0)nativeQueueWindow(-lease,timestamps);
        }
        long elapsed=SystemClock.elapsedRealtime()-observation.start;
        long cpuMs=android.os.Process.getElapsedCpuTime()-cpu;
        JSONObject row=new JSONObject().put("arm",rust?"RUST_NDK":"MEDIA3").put("codecActual",actual)
            .put("decodedFrames",decoded).put("textureUpdates",observation.frames).put("firstTextureUpdateMs",observation.first)
            .put("firstTextureElapsedMs",observation.first>=0?observation.start+observation.first:-1)
            .put("lastTextureElapsedMs",observation.lastUpdateMs)
            .put("elapsedMs",elapsed).put("processCpuMs",cpuMs)
            .put("maxTextureUpdateGapMs",observation.maxTextureUpdateGapMs)
            .put("processCpuPercent",100.0*cpuMs/Math.max(1,elapsed))
            .put("thermalPlaybackAdaptation",policyChanges.getSnapshot().getEnabled()).put("thermalStart",armThermal).put("thermalEnd",thermal()).put("thermalChangedDuringArm",thermalChanged)
            .put("pssBeforeKiB",pssBefore).put("pssAfterKiB",android.os.Debug.getPss()).put("nativeFirstReleaseRequestMs",firstRelease);
        if(origin!=null)row.put("httpSource",rust?rustSource:"MEDIA3_HTTP");
        row.put("decoderInitializations",rowDecoderInitializations);
        boolean observed=codec.equals(actual)&&observation.first>=0&&rowDecoderInitializations==1;
        if(rowDecoderInitializations!=1)
            row.put("reason",moving?"HTTP_DECODER_REINITIALIZED_OR_MISSING":"DECODER_REINITIALIZED_OR_MISSING");
        if(resize!=null){
            boolean reached=PlanA25PlayerComparison.continuousResize(widths,resize[0],resize[1],rowDecoderInitializations);
            row.put("outputWidthRuns",widths[3])
                .put("firstThreeOutputWidths",new JSONArray(java.util.Arrays.copyOf(widths,3)));
            if(!reached)row.put("reason","CONTINUOUS_OUTPUT_SIZES_OR_DECODER_UNVERIFIED");
            observed &= reached;
        }
        if(seek){
            JSONArray steps=new JSONArray();
            if(rapid!=null)row.put("supersededTargetUs",rapid.obsolete());
            long[] targets=rapid!=null?rapid.targets():PlanA25PlayerComparison.seekTargets(sampleDurationUs);
            long[] triggers=rapid!=null?rapid.triggers():PlanA25PlayerComparison.seekTriggers(sampleDurationUs);
            long[] latched={-1,-1};
            String issue=observation.seekTrace.verify(rust,triggers,targets,latched);
            row.put("textureClock",rust?"NDK_BUFFER_PTS":"MEDIA3_RENDER_TIMESTAMP")
                .put("textureTargetsVerified",issue==null);
            if(issue!=null){observed=false;row.put("reason",issue);}
            for(int i=0;i<targets.length;i++){
                boolean correct=seekTiming[i]>=0&&PlanA25PlayerComparison.targetFrame(targets[i],seekPts[i]);
                observed&=correct;
                steps.put(new JSONObject().put("targetUs",targets[i]).put("firstSubmittedPtsUs",seekPts[i])
                    .put("firstTargetTexturePtsUs",latched[i]).put("dispatchToSubmissionMs",seekTiming[i]).put("targetVerified",correct));
            }
            row.put("seekSteps",steps);
        }else observed&=decoded>=count*9/10&&observation.frames>=count*9/10;
        if(cutoverUs>=0){
            observed&=rowDecoderInitializations==1&&PlanA25PlayerComparison.cutoverObserved(cutoverUs,cutReceipt);
            row.put("lastOldCameraPtsUs",cutReceipt[0])
                .put("firstNewCameraPtsUs",cutReceipt[1]).put("releaseRequestGapUs",cutReceipt[2])
                .put("firstNewCameraReleaseRequestMs",cutReceipt[3])
                .put("cutoverEvidence","CODEC_RELEASE_REQUEST_NOT_PHYSICAL_PRESENTATION");
        }
        if(origin!=null){
            transportEvidence(row,origin);
            long fault = origin.getGapAtNs();
            if (fault > 0) {
                String placement = observation.firstTextureNs == 0 ? "NO_TEXTURE_OBSERVED" :
                    fault < observation.firstTextureNs ? "BEFORE_FIRST_TEXTURE" :
                    fault > observation.lastTextureNs ? "AFTER_LAST_TEXTURE" : "DURING_TEXTURE_OUTPUT";
                row.put("httpPausePlacement", placement);
            }
            if (origin.getFailureCount()!=0) { observed=false; row.put("reason","HTTP_ORIGIN_FAILURE"); }
            if(origin.getPublication()!=null){
                boolean advanced=origin.getPublication().afterFinalRelease(observation.lastTextureNs);
                row.put("outputAfterFinalRelease",advanced);
                observed &= advanced && origin.getRequestCount()>0 && origin.getServedBytes()>=origin.getPublication().getMediaBytes()
                    && decoded*10>=count*9 && observation.frames*10>=count*9;
            }else if(origin.getFaultMode()==PlanA25LoopbackOrigin.FaultMode.NONE){
                observed&=origin.getMeasuredBandwidthBps()>0&&origin.getServedBytes()>=input.length()&&origin.getFailureCount()==0;
            }else if(!origin.getGapInjected()||origin.getServedBytes()<=origin.getGapAtBytes()){
                observed=false;
                row.put("reason","INCOMPLETE_HTTP_INTERRUPTION_EVIDENCE");
            }else if((origin.getFaultMode()==PlanA25LoopbackOrigin.FaultMode.DURING_OUTPUT &&
                    !"DURING_TEXTURE_OUTPUT".equals(row.optString("httpPausePlacement"))) ||
                (origin.getFaultMode()==PlanA25LoopbackOrigin.FaultMode.BEFORE_OUTPUT &&
                    !"BEFORE_FIRST_TEXTURE".equals(row.optString("httpPausePlacement")))){
                observed=false;
                row.put("reason","REQUESTED_HTTP_PHASE_MISSED");
            }else if(origin.getFaultOffset()>=0&&origin.getFirstResumeOffset()<0){
                observed=false;
                row.put("reason","NO_REQUEST_RESUMED_TRUNCATED_RESPONSE");
            }else if(rust&&origin.getFaultOffset()>=0&&origin.getFirstResumeOffset()!=origin.getFaultOffset()){
                observed=false;
                row.put("reason","RUST_RANGE_RESUME_OFFSET_MISMATCH");
            }
        }
        return row.put("result",observed?"OBSERVED":"UNVERIFIED");
    }

    private static JSONObject transportEvidence(JSONObject row,PlanA25LoopbackOrigin origin)throws Exception{
        long[] queue=origin.getFaultQueue();
        if(queue!=null)PlanA25PlayerComparison.recordQueue(row,queue);
        if(origin.getUpstream()!=null) {
            origin.getUpstream().write(row);
            row.put("httpQueueSampleNs",origin.getQueueSampleNs());
        }
        return row.put("httpFaultMode",origin.getFaultMode().name()).put("httpBytes",origin.getServedBytes()).put("httpRequests",origin.getRequestCount())
            .put("httpPacedBandwidthBps",origin.getBandwidthBps()).put("httpMeasuredBandwidthBps",origin.getMeasuredBandwidthBps())
            .put("cancelledHttpResponses", origin.getCancelledResponses())
            .put("httpOriginErrors",origin.getFailureCount()).put("httpInterruptionReached",origin.getGapInjected())
            .put("httpFaultFileOffset",origin.getGapFileOffset()).put("httpInterruptionAtBytes",origin.getGapAtBytes()).put("httpTruncatedFileOffset",origin.getFaultOffset())
            .put("httpFirstRequestCoveringTruncationOffset",origin.getFirstResumeOffset());
    }

    private boolean publicationPhase(JSONObject report,Surface surface,String codec,int count,boolean rustFirst)throws Exception{
        phase("Indexing release times for live-edge comparison",15000);
        JSONArray arms=new JSONArray();
        JSONObject trial=new JSONObject().put("scope","CLEAR_REPLAY_CLOCKED_PUBLICATION")
            .put("providerLiveAbr","UNAVAILABLE").put("result","IN_PROGRESS").put("arms",arms);
        report.put("publication",trial);
        ReplayBufferWindow.Index index;
        try {
            index=ReplayBufferWindow.inspect(normalized,count);
            ReplayPublication schedule=new ReplayPublication(index);
            trial.put("scheduleSha256",schedule.getScheduleSha256()).put("durationUs",schedule.getDurationUs())
                .put("mediaBytes",schedule.getMediaBytes()).put("sampleSha256",report.getString("sampleSha256"));
        } catch(IOException|RuntimeException invalid){
            trial.put("result","UNAVAILABLE").put("reason","NO_BOUNDED_PUBLICATION_INDEX");
            checkpoint(report);
            return false;
        }
        boolean[] order=PlanA25PlayerComparison.order(rustFirst,2);
        for(int i=0;i<order.length;i++){
            phase("Clocked publication "+(i+1)+"/"+order.length+" "+(order[i]?"Rust NDK":"Media3"),35000);
            trial.put("activeArm",i+1);
            checkpoint(report);
            ReplayPublication schedule=new ReplayPublication(index);
            // No artificial disconnect in this trial. The independent byte and
            // motion fault arms keep their original controls.
            JSONObject row;
            try(PlanA25LoopbackOrigin origin=new PlanA25LoopbackOrigin(normalized,false,0,PlanA25LoopbackOrigin.FaultMode.NONE)){
                origin.setPublication(schedule);
                row=runArm(surface,codec,order[i],count,false,origin);
            }
            long[] r=schedule.receipt();
            row.put("scheduleSha256",schedule.getScheduleSha256()).put("sampleSha256",report.getString("sampleSha256"))
                .put("prefixBytes",r[0]).put("blockedUs",r[1]).put("waitsDuringMotion",r[2])
                .put("motionUs",r[3]).put("publishedUs",r[4]).put("firstWriteUs",r[5]).put("lastWriteUs",r[6]);
            if(r[0]!=schedule.getMediaBytes() || r[1]<=0 || r[2]<1 || r[3]<0 || r[3]>=schedule.getDurationUs()
                || r[4]<schedule.getDurationUs() || r[5]<0 || r[5]>r[3] || r[6]<r[4] ||
                !trial.getString("scheduleSha256").equals(schedule.getScheduleSha256()))
                row.put("result","UNVERIFIED").put("publicationReason","RELEASE_DURING_OUTPUT_UNVERIFIED");
            arms.put(row);
            trial.put("pairs",pairedRows(arms,false,false));
            checkpoint(report);
        }
        JSONArray pairs=trial.getJSONArray("pairs");
        boolean matched=pairs.length()==2;
        for(int i=0;i<pairs.length();i++)matched&="MATCHED_SCREEN_ONLY".equals(pairs.getJSONObject(i).optString("status"));
        matched&=sha(normalized).equals(report.getString("sampleSha256"));
        trial.put("result",matched?"MATCHED_SCREEN_ONLY":"UNVERIFIED").remove("activeArm");
        checkpoint(report);
        return matched;
    }

    private JSONArray pairedRows(JSONArray rows,boolean seek,boolean initialPair)throws Exception{
        JSONArray pairs=new JSONArray();
        for(int i=0;i+1<rows.length();i+=2){
            JSONObject first=rows.getJSONObject(i),second=rows.getJSONObject(i+1);
            JSONObject media="MEDIA3".equals(first.optString("arm"))?first:second;
            JSONObject rust=media==first?second:first;
            String reason=PlanA25PlayerComparison.rejection(media,rust);
            if("ARM_EVIDENCE_INCOMPLETE".equals(reason)){
                String specific=rust.optString("reason",media.optString("reason"));
                if(!specific.isEmpty())reason=specific;
            }
            if(initialPair&&i==0&&reason==null)reason="INITIAL_PROCESS_PAIR_REPORTED_SEPARATELY";
            JSONObject pair=new JSONObject().put("firstEngine",first.getString("arm"))
                .put("status",reason==null?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                .put("reason",reason==null?JSONObject.NULL:reason);
            if(reason==null){
                if(seek){
                    JSONArray deltas=new JSONArray();
                    for(int step=0;step<2;step++)deltas.put(
                        rust.getJSONArray("seekSteps").getJSONObject(step).getLong("dispatchToSubmissionMs")-
                        media.getJSONArray("seekSteps").getJSONObject(step).getLong("dispatchToSubmissionMs"));
                    pair.put("seekSubmissionDeltaMs",deltas);
                }else pair.put("firstTextureUpdateDeltaMs",rust.getLong("firstTextureUpdateMs")-media.getLong("firstTextureUpdateMs"))
                    .put("cpuPercentagePointDelta",rust.getDouble("processCpuPercent")-media.getDouble("processCpuPercent"));
            }
            pairs.put(pair);
        }
        return pairs;
    }

    /** Runs the same forward/backward commands based on programme PTS on each engine.
     * Capture a verified target-range submission, not a position callback or physical frame. */
    private final class Media3SeekScript {
        private final long[] triggers,targets;
        private final PlanA25PlayerComparison.RapidSeek rapid;
        private final long[] timing;
        private final long[] pts;
        private int next;
        private long dispatchMs=-1;

        Media3SeekScript(long[] timing,long[] pts,PlanA25PlayerComparison.RapidSeek rapid){
            this.rapid=rapid;
            this.triggers=rapid!=null?rapid.triggers():PlanA25PlayerComparison.seekTriggers(sampleDurationUs);
            this.targets=rapid!=null?rapid.targets():PlanA25PlayerComparison.seekTargets(sampleDurationUs);
            this.timing=timing;
            this.pts=pts;
        }

        synchronized void frame(ExoPlayer player,long presentationUs){
            // Record the first post-dispatch submission even when stale. Waiting
            // for a matching timestamp would conceal an obsolete frame.
            if(dispatchMs>=0&&dispatchMs!=Long.MAX_VALUE){
                timing[next-1]=SystemClock.elapsedRealtime()-dispatchMs;
                pts[next-1]=presentationUs;
                dispatchMs=-1;
            }
            if(dispatchMs>=0||next>=triggers.length||presentationUs<triggers[next])return;
            long target=targets[next++];
            // Reset the timer at actual dispatch on the player application thread.
            dispatchMs=Long.MAX_VALUE;
            main.post(()->{
                synchronized(this){
                    dispatchMs=SystemClock.elapsedRealtime();
                    if(rapid!=null)player.seekTo((rapid.obsolete()+999)/1000);
                    player.seekTo((target+999)/1000);
                }
            });
        }
    }

    private JSONObject media3(Surface surface,String codec,boolean seek,long[] seekTiming,long[] seekPts,String url,File input,long cutoverUs,long[] cutReceipt,long[] widths,PlanA25PlayerComparison.RapidSeek rapid,DecoderQueueWindow window,SeekTextureTrace textureTrace,ReplayBufferWindow upstream)throws Exception{
        CountDownLatch ended=new CountDownLatch(1);String[] actual={""};PlaybackException[] error={null};
        int[] initializations={0};
        long startedAt=SystemClock.elapsedRealtime();
        ExoPlayer player=onMain(()->{
            DefaultRenderersFactory factory=new DefaultRenderersFactory(this){
                @Override protected androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory getCodecAdapterFactory(){
                    var factory=super.getCodecAdapterFactory();
                    return window==null?factory:window.wrap(factory);
                }
            }.setMediaCodecSelector((mime,secure,tunnel)->{
                ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> list=new ArrayList<>();
                if(!secure&&!tunnel&&"video/hevc".equals(mime))for(var info:MediaCodecSelector.DEFAULT.getDecoderInfos(mime,false,false))
                    if(info.name.equals(codec))list.add(info);
                return list;
            });
            ExoPlayer.Builder builder=new ExoPlayer.Builder(this,factory);
            if(upstream!=null){
                androidx.media3.datasource.DataSource.Factory reads=()->{
                    var source=new androidx.media3.datasource.DefaultHttpDataSource.Factory().createDataSource();
                    source.addTransferListener(upstream.listener());
                    return source;
                };
                builder.setMediaSourceFactory(new androidx.media3.exoplayer.source.DefaultMediaSourceFactory(reads));
            }
            ExoPlayer p=builder.build();
            try{
                if(widths!=null){
                    p.setVideoFrameMetadataListener((pts,release,format,output)->{
                        if(output!=null&&output.containsKey(MediaFormat.KEY_WIDTH))
                            PlanA25PlayerComparison.observeWidth(widths,output.getInteger(MediaFormat.KEY_WIDTH));
                    });
                }else if(seek){
                    Media3SeekScript script=new Media3SeekScript(seekTiming,seekPts,rapid);
                    p.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT);
                    p.setVideoFrameMetadataListener((pts,release,format,mediaFormat)->{
                        textureTrace.scheduled(release,pts);
                        script.frame(p,pts);
                    });
                }else if(cutoverUs>=0){
                    long[] lastRequest={-1};
                    p.setVideoFrameMetadataListener((pts,release,format,mediaFormat)->{
                        long now=System.nanoTime();
                        if(pts<cutoverUs){
                            cutReceipt[0]=pts;
                            lastRequest[0]=now;
                        }else if(cutReceipt[1]<0&&lastRequest[0]>0){
                            cutReceipt[1]=pts;
                            cutReceipt[2]=(now-lastRequest[0])/1000;
                            cutReceipt[3]=SystemClock.elapsedRealtime()-startedAt;
                        }
                    });
                }
                p.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener(){
                    public void onVideoDecoderInitialized(EventTime t,String n,long i,long d){actual[0]=n;initializations[0]++;}
                });
                p.addListener(new Player.Listener(){
                    public void onPlaybackStateChanged(int s){if(s==Player.STATE_ENDED)ended.countDown();}
                    public void onPlayerError(PlaybackException e){error[0]=e;ended.countDown();}
                });
                p.setVideoSurface(surface);p.setMediaItem(MediaItem.fromUri(url==null?android.net.Uri.fromFile(input):android.net.Uri.parse(url)));p.prepare();p.play();return p;
            }catch(RuntimeException e){p.release();throw e;}
        });
        try{
            if(!ended.await(widths!=null||rapid!=null?25:18,TimeUnit.SECONDS))throw new IOException("Media3 timeout");if(error[0]!=null)throw error[0];
            return onMain(()->{var counters=player.getVideoDecoderCounters();if(counters==null)throw new IOException("No decoder counters");
                counters.ensureUpdated();return new JSONObject().put("decoded",counters.renderedOutputBufferCount).put("actual",actual[0]).put("decoderInitializations",initializations[0]);});
        }finally{onMain(()->{player.release();return null;});}
    }
    private int thermal(){android.os.PowerManager p=getSystemService(android.os.PowerManager.class);return p==null?-1:p.getCurrentThermalStatus();}
    private static String sha(File file)throws Exception{
        java.security.MessageDigest d=java.security.MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){byte[] b=new byte[65536];for(int n;(n=in.read(b))!=-1;)d.update(b,0,n);}
        StringBuilder out=new StringBuilder();for(byte b:d.digest())out.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return out.toString();
    }
    private void abort(String reason){
        if(!finished.compareAndSet(false,true))return;
        failsafe.terminal(3000);
        // A user stop, a surface callback or the watchdog must never wait
        // for a codec worker blocked in an AtomicFile write.
        new Thread(()->saveInterruption(reason),"a31-interrupted-export").start();
    }
    private synchronized void saveInterruption(String reason){
        try{
            JSONObject partial=new JSONObject(snapshot).put("result","INCOMPLETE").put("reason",reason).put("lastStage",phases.stage())
                .put("probeElapsedMs",SystemClock.elapsedRealtime()-probeStartedMs);
            persist(partial.toString());
        }catch(Exception failure){android.util.Log.e("PitwallPlayerProbe","Interrupted checkpoint unavailable",failure);}
        cleanup();
        exportReport();
        // Keep the lease until the blocked playback thread and every file
        // owner have been retired by process exit.
        android.os.Process.killProcess(android.os.Process.myPid());
    }
    private void cleanup(){
        for(File file:new File[]{raw,normalized,extraRaw,extraNormalized,programmeRaw,programmeNormalized,programmeSeekSample,programmeAv,switchRaw,
            switchNormalized,renditionRaw,renditionNormalized}) if(file!=null)file.delete();
        if(adaptiveDirectory!=null){
            File[] clips=adaptiveDirectory.listFiles();
            if(clips!=null)for(File clip:clips)clip.delete();
            adaptiveDirectory.delete();
        }
    }
    private void exportReport(){
        try{
            BenchmarkPublication.exportReplay(this,getIntent().getStringExtra("token"));
            new File(getFilesDir(),"a23-"+getIntent().getStringExtra("token")+"-exported").createNewFile();
        }catch(Exception error){
            android.util.Log.e("PitwallPlayerProbe","Comparison export failed",error);
        }
    }
    @Override protected void onPause() {
        backgrounded=true;
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        backgrounded=false;
    }
    @Override protected void onDestroy(){
        if (policyRegistered) { unregisterReceiver(policyChanges); policyRegistered = false; }
        if(power!=null&&thermalListener!=null)power.removeThermalStatusListener(thermalListener);
        if(admitted&&!finished.get())abort("ACTIVITY_DESTROYED");
        super.onDestroy();
    }
}

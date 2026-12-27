package app.grandvisor.a7;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.ByteArrayDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.extractor.Extractor;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import static app.grandvisor.a7.PreviewStage.check;
import static app.grandvisor.a7.PreviewPolicy.*;

/** New experiments only. The original A/B/C screen is still independently runnable. */
public final class PreviewScreen extends Activity implements SurfaceHolder.Callback {
    static long us() { return System.nanoTime()/1000; }
    final StringBuffer report=new StringBuffer();
    // HTTP completion and the rendered picture can arrive together. Publish
    // each event to both destinations in the same order for exact exports.
    synchronized void log(String s) {
        Log.i("A7P",s);
        report.append(s).append('\n');
    }
    final Handler ui=new Handler(Looper.getMainLooper());
    String[] cases={"fresh","picker","director","pool8","pool25","pool22"};
    SurfaceHolder holder;
    int index;
    boolean tv, low;
    Cell current;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        PreviewPolicy.test();
        MovingPool.test();
        if(getIntent().getBooleanExtra("compact",false))
            cases=new String[]{"compactFresh","pair","compactDirector"};
        if(getIntent().getBooleanExtra("switches",false))
            cases=getIntent().getBooleanExtra("traceOnly",false)
                    ? new String[]{"deadline96"} : SwitchTrials.MODES;
        if(getIntent().getBooleanExtra("delivery",false)) cases=SwitchTrials.DELIVERY;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String profile=getIntent().getStringExtra("profile");
        tv=profile!=null && profile.startsWith("tv");
        low=tv && profile.endsWith("lowram");
        if(getIntent().getBooleanExtra("report",false))
            log("PROFILE device="+(tv?"tv":"phone")+" lowRam="+low+" api="+android.os.Build.VERSION.SDK_INT);
        SurfaceView target=new SurfaceView(this);
        target.getHolder().setFixedSize(640,360);
        target.getHolder().addCallback(this);
        setContentView(target);
    }
    public void surfaceCreated(SurfaceHolder h) { holder=h; ui.postDelayed(this::next,6000); }
    public void surfaceChanged(SurfaceHolder h,int format,int w,int height) {}
    public void surfaceDestroyed(SurfaceHolder h) {
        holder=null;
        if(current!=null) current.finish(new IllegalStateException("surface lost"));
    }
    void next() {
        if(holder==null || isDestroyed() || isFinishing()) return;
        if(!hasWindowFocus()) { ui.postDelayed(this::next,200); return; }
        if(index==cases.length) {
            log("FINISHED");
            current=null;
            if(getIntent().getBooleanExtra("report",false)) {
                setResult(RESULT_OK,new android.content.Intent().putExtra("report",report.toString()));
                finish();
            }
            return;
        }
        current=new Cell(cases[index++]);
        current.run();
    }

    final class Cell implements AnalyticsListener {
        final String mode;
        final SwitchTrials switches;
        int activeAtChoice;
        void record(String s) { log(s); }
        boolean tvProfile() { return tv; }
        boolean lowProfile() { return low; }
        void memory(ActivityManager.MemoryInfo info) { getSystemService(ActivityManager.class).getMemoryInfo(info); }
        android.content.res.AssetManager assets() { return getAssets(); }
        final boolean picker, director, fresh, hidden, pair, compact;
        final String mainKey, soloKey, pickKey;
        final int count, total;
        final PreviewStage stage;
        final HandlerThread thread=new HandlerThread("preview-egl");
        final PreviewSource source=new PreviewSource();
        final Random seed=new Random(7149);
        final AtomicBoolean ended=new AtomicBoolean();
        final int[] order;
        final String tag;
        Handler render;
        ExoPlayer player;
        volatile AudioTrack track;
        volatile int tracks, decoders, releases, drops, stalls, jumps, sinkErrors;
        volatile String codec="none";
        volatile long started, lastVideo;
        volatile boolean playing;
        int frame=-1, phase=-1, head, trial, choice, firstFrame, ready, previousMask;
        int headStart, audioStart, stallStart, dropStart, target=-1, at, horizon, startMask;
        int budget, cue, candidate, skipped;
        long recentGap;
        int lastUnderruns,lastStalls;
        long request, first, open, readyAt, worstGap, gap, maxHeadGap, headGap, lastHead;
        long startCpu, firstMain, upgrade, hdSince;
        boolean upgrading;
        Cell(String mode) {
            this.mode=mode; tag=" mode="+mode;
            switches=(java.util.Arrays.asList(SwitchTrials.MODES).contains(mode) || java.util.Arrays.asList(SwitchTrials.DELIVERY).contains(mode))?new SwitchTrials(mode,source):null;
            pair=mode.equals("pair");
            compact=pair || mode.startsWith("compact") || switches!=null && !switches.moving;
            picker=mode.equals("picker"); director=mode.equals("director") || mode.equals("compactDirector");
            fresh=mode.equals("fresh") || mode.equals("compactFresh") || switches!=null && !switches.moving; hidden=mode.startsWith("pool");
            count=compact ? 2:hidden ? Integer.parseInt(mode.substring(4)):4;
            total=switches!=null?SwitchTrials.PHASES.length:pair?100:hidden?count:director?10:8;
            mainKey=switches!=null?source.base:compact?"base":"main";
            pickKey=compact?"likely":"pick";
            soloKey=compact?"compact":"solo";
            if(compact && getIntent().getBooleanExtra("shortQueue",false))
                source.videoLeadUs=120_000;
            stage=new PreviewStage(count,switches!=null && switches.moving);
            order=new int[count];
            for(int i=0;i<count;i++) order[i]=i+1;
            for(int i=count-1;i>0;i--) {
                int j=seed.nextInt(i+1), tmp=order[i]; order[i]=order[j]; order[j]=tmp;
            }
        }
        void run() {
            log("BEGIN"+tag+" slots="+count+" total="+total+" leadUs="+source.videoLeadUs);
            thread.start(); render=new Handler(thread.getLooper());
            render.post(()->{
                try {
                    if(switches!=null) {
                        switches.load(source,getAssets());
                    } else if(hidden || pair) {
                        source.next=mode;
                        source.add(getAssets(),mode);
                    } else {
                        source.next=mainKey;
                        source.add(getAssets(),mainKey);
                        for(int i=1;i<=count;i++) {
                            if(fresh || director) source.add(getAssets(),soloKey+i);
                            if(picker || director) source.add(getAssets(),pickKey+i);
                            if(picker) source.add(getAssets(),"upgrade"+i);
                        }
                    }
                    stage.open(holder.getSurface());
                    stage.listen(unused->{
                        if(ended.get()) return;
                        try { sample(); } catch(Throwable t) { finish(t); }
                    },render);
                    ui.post(()->{
                        if(ended.get()) return;
                        try { start(); } catch(Throwable t) { finish(t); }
                    });
                } catch(Throwable t) { finish(t); }
            });
        }
        void start() {
            started=us(); startCpu=android.os.Process.getElapsedCpuTime();
            DefaultRenderersFactory factory=new DefaultRenderersFactory(PreviewScreen.this) {
                @Override protected MediaCodecAdapter.Factory getCodecAdapterFactory() {
                    MediaCodecAdapter.Factory delegate=super.getCodecAdapterFactory();
                    return configuration -> {
                        MediaCodecAdapter codec=delegate.createAdapter(configuration);
                        return switches!=null && "video/hevc".equals(configuration.format.sampleMimeType)
                                ? new LateVideoAdapter(codec,source):codec;
                    };
                }
                @Override protected AudioSink buildAudioSink(Context context,boolean fp,boolean params) {
                    return new DefaultAudioSink.Builder(context).setAudioTrackProvider((cfg,attr,id,ctx)->{
                        AudioTrack t=DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(cfg,attr,id,ctx);
                        tracks++;
                        track=t;
                        return t;
                    }).build();
                }
            };
            player=new ExoPlayer.Builder(PreviewScreen.this,factory)
                .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(1000,2000,0,0).build())
                .build();
            player.addAnalyticsListener(this);
            player.addListener(new Player.Listener() {
                @Override public void onPlayerError(PlaybackException e) { finish(e); }
                @Override public void onPlaybackStateChanged(int s) {
                    if(playing && s==Player.STATE_BUFFERING) stalls++;
                }
                @Override public void onPositionDiscontinuity(Player.PositionInfo a,Player.PositionInfo b,int why) {
                    if(playing) jumps++;
                }
            });
            player.setVideoSurface(stage.input);
            player.setMediaSource(new ProgressiveMediaSource.Factory(
                    ()->new ByteArrayDataSource(new byte[65536]),()->new Extractor[]{source})
                    .createMediaSource(MediaItem.fromUri("memory://a7/preview")));
            player.prepare(); player.play();
            poll();
        }
        void poll() {
            if(ended.get()) return;
            // Reserve during buffering only. Count the whole interval, including recovery.
            boolean buffering=player.getPlaybackState()==Player.STATE_BUFFERING;
            source.pressure=buffering || player.getTotalBufferedDuration()<100 ||
                    (playing && us()-lastVideo>85_000);
            source.clock=player.getCurrentPosition()*1000+(buffering?600_000:0);
            if(us()-started>(pair || switches!=null ? 145_000_000:90_000_000) || (lastVideo==0 ? us()-started>10_000_000:us()-lastVideo>5_000_000)) {
                finish(new IllegalStateException("watchdog position="+source.clock+" queued="+source.submitted+" state="+player.getPlaybackState()+" head="+head));
            } else ui.postDelayed(this::poll,10);
        }
        @Override public void onVideoDecoderInitialized(EventTime e,String name,long t,long d) {
            decoders++; codec=name;
        }
        @Override public void onVideoDecoderReleased(EventTime e,String name) { releases++; }
        @Override public void onDroppedVideoFrames(EventTime e,int n,long elapsed) { drops+=n; }
        @Override public void onAudioUnderrun(EventTime e,int size,long duration,long elapsed) { sinkErrors++; }
        int underruns() { return track==null ? -1:track.getUnderrunCount(); }

        void sample() {
            stage.frame(picker || pair || switches!=null && switches.moving && trial%2==0,choice);
            long now=us();
            int delta=phase<0?1:Math.floorMod(stage.stamp-phase,96);
            if(delta==0) return;
            check(delta<48,"backward or stalled picture");
            if(frame>=0) {
                long d=now-lastVideo;
                worstGap=Math.max(worstGap,d);
                recentGap=Math.max(recentGap,d);
                if(request!=0) gap=Math.max(gap,d);
                frame+=delta; skipped+=delta-1;
            } else {
                firstMain=now-started; frame=stage.stamp;
            }
            phase=stage.stamp; lastVideo=now;
            int mask=picker || pair?stage.visible:stage.active;
            ready=mask & previousMask;
            previousMask=mask;
            int position=track==null?0:track.getPlaybackHeadPosition();
            if(lastHead!=0) {
                maxHeadGap=Math.max(maxHeadGap,now-lastHead);
                if(request!=0) headGap=Math.max(headGap,now-lastHead);
            }
            if(position>head) lastHead=now;
            check(position>=head,"audio reversed");
            head=position;
            if(!playing && position>0) {
                playing=true;
                log("START"+tag+" mainUs="+firstMain+" bothUs="+(now-started)+" codec="+codec);
            }
            if((hidden || pair) && readyAt==0 && Integer.bitCount(ready)==count) {
                readyAt=now;
                log("READY"+tag+" moving="+count+" fromStartUs="+(now-started));
            }
            if(!playing || frame<20) return;
            if(switches!=null && switches.moving && open!=0 && request==0 && target>frame)
                switches.refresh(this);
            if(upgrading) {
                check(stage.promoted!=0,"lost onboard while upgrading");
                if(stage.hd==choice) {
                    if(hdSince==0) hdSince=now;
                    else {
                        log("UPGRADE"+tag+" trial="+trial+" cam="+choice+" firstUs="+(hdSince-request)+
                                " motionUs="+(now-request)+" gapUs="+gap+" underruns="+(underruns()-audioStart));
                        if(switches!=null) {
                            source.next=mainKey;
                            open=0;
                        }
                        choice=0; upgrading=false; request=0; hdSince=0;
                        target=frame+13;
                    }
                }
                check(now-upgrade<5_000_000,"quality timeout");
                return;
            }
            if(request!=0) {
                check(now-request<5_000_000,"motion timeout");
                if(stage.promoted==0) { check(first==0,"lost selection"); return; }
                if(first==0) { first=now; firstFrame=frame; return; }
                if(frame==firstFrame || head<=headStart) return;
                complete(now);
                return;
            }
            if(trial==total) {
                if(frame>=target) finish(null);
                return;
            }
            if(fresh && mask!=0) return;
            if(switches!=null && switches.moving && open==0) {
                if(mask!=0 || stage.hd!=0) return;
                open=us();
                target=switches.open(this);
                return;
            }
            if(picker && open==0) {
                open=us(); source.next="pick4";
                log("OPEN"+tag+" frame="+frame);
            }
            if(picker && readyAt==0) {
                if(ready!=15) return;
                readyAt=now;
                log("READY"+tag+" moving=4 openUs="+(now-open)+" fromStartUs="+(now-started));
            }
            if((hidden || pair) && readyAt==0) return;
            if(director && open==0) {
                if(mask!=0) return;
                prepareDirector();
                return;
            }
            if(target<0) {
                // Stratify surprise selections across the entire closed group.
                int desired=switches!=null?(switches.network?SwitchTrials.NET_PHASES:SwitchTrials.PHASES)[trial]:12*((trial*5+3)%8)+seed.nextInt(12);
                target=fresh?frame+3+Math.floorMod(desired-phase-3,96):frame+10+seed.nextInt(12);
                return;
            }
            if(frame<target) return;
            int camera=director || switches!=null && switches.moving?candidate:order[trial%count];
            if(fresh) check(mask==0,"fresh camera already resident");
            if(picker || pair || hidden) check(ready==(1<<count)-1,"pool lost");
            check(!picker || stage.hd!=camera,"already high");
            headStart=head; stallStart=stalls; dropStart=drops; audioStart=underruns();
            gap=0; headGap=0; first=0; at=frame; horizon=source.submitted;
            startMask=ready; request=us();
            choice=camera;
            activeAtChoice=mask;
            if(switches!=null) switches.request(this,camera);
            else if(fresh || (director && choice>budget)) source.next=soloKey+camera;
        }
        void prepareDirector() {
            ActivityManager.MemoryInfo mem=new ActivityManager.MemoryInfo();
            getSystemService(ActivityManager.class).getMemoryInfo(mem);
            // Synthetic event hints, with an occasional surprise outside the leading group.
            cue=trial%Cue.values().length;
            int lead=trial<5?2600:450;
            Candidate[] hints=new Candidate[count];
            for(int i=0;i<hints.length;i++) hints[i]=new Candidate(i+1,Cue.values()[(cue+i)%5],lead+200*i);
            int cap=budget(tv,low,count,mem.availMem,trial%3==2?1000000:4000000,compact?662000:500000,
                    recentGap,underruns()>lastUnderruns || stalls>lastStalls);
            recentGap=0; lastUnderruns=underruns(); lastStalls=stalls;
            int selected=rank(hints,cap);
            budget=Integer.bitCount(selected);
            check(selected==(1<<budget)-1,"unexpected fixture rank");
            candidate=trial%3==2?count:1;
            open=us();
            if(budget>0) source.next=pickKey+budget;
            target=frame+lead/20;
            log("HINT"+tag+" event="+hints[0].cue+" budget="+budget+" leadMs="+lead+
                    " slot="+candidate+" availableMiB="+(mem.availMem>>20));
        }
        void complete(long now) {
            trial++;
            long elapsed=now-request;
            boolean resident=(startMask&(1<<(choice-1)))!=0;
            log("ROW"+tag+" trial="+trial+" cam="+choice+" frame="+at+" phase="+at%96+
                    " ready="+Integer.bitCount(startMask)+" resident="+resident+" ahead="+(horizon-at)+
                    " cut="+source.cut+" firstUs="+(first-request)+" motionUs="+elapsed+
                    " gapUs="+gap+" headDelta="+(head-headStart)+" headGapUs="+headGap+
                    " underruns="+(underruns()-audioStart)+" decoders="+decoders+" releases="+releases+
                    " tracks="+tracks+" stalls="+(stalls-stallStart)+" drops="+(drops-dropStart)+
                    " jumps="+jumps+" errors="+sinkErrors+" fromOpenUs="+(open==0?-1:now-open)+
                    " budget="+budget+" cue="+(director?Cue.values()[cue]:"none")+
                    (switches==null?"":switches.details(this)));
            if(picker || switches!=null && switches.moving) {
                // Only switch to the 540p crop when its optical identity and phase both match.
                upgrading=true; upgrade=now;
                source.next=(switches==null?"upgrade":"focus")+choice;
            } else {
                choice=0; request=0; target=trial==total?frame+15:-1;
                if(!hidden && !pair) { source.next=mainKey; open=0; }
            }
        }
        void finish(Throwable error) {
            if(!ended.compareAndSet(false,true)) return;
            source.stopped=true;
            render.post(()->{
                if(error!=null) {
                    log("FAIL"+tag+" trial="+(trial+1)+" reason="+error.getClass().getSimpleName());
                    Log.e("A7P","Lab error",error);
                }
                long cpu=android.os.Process.getElapsedCpuTime()-startCpu;
                long duration=us()-started;
                log("END"+tag+" n="+trial+" codec="+codec+" decoders="+decoders+" releases="+releases+
                        " tracks="+tracks+" stalls="+stalls+" jumps="+jumps+" drops="+drops+
                        " skipped="+skipped+" gapUs="+worstGap+" headGapUs="+maxHeadGap+
                        " underruns="+underruns()+" errors="+sinkErrors+" bytes="+source.bytes+
                        " flushes="+source.flushes+" codecBytes="+source.codecBytes+
                        " durationUs="+duration+" cpuMs="+cpu+" pssKiB="+android.os.Debug.getPss());
                ui.post(()->{
                    if(player!=null) player.release();
                    render.post(()->{
                        stage.close();
                        thread.quitSafely();
                        ui.postDelayed(PreviewScreen.this::next,450);
                    });
                });
            });
        }
    }
}

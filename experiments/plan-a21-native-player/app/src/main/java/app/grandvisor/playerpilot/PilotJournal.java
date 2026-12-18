package app.grandvisor.playerpilot;

import android.content.Context;
import android.os.SystemClock;
import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/** Only synthetic fixture diagnostics. One writer process, atomic report and
 * append-only stage log. A blocked playback thread cannot block the watchdog. */
final class PilotJournal {
    private final File directory;
    volatile long deadline;
    volatile String stage = "SETUP";
    volatile boolean finished;
    private long nativeOuterDeadline;
    private long nativeOffset;
    private volatile String nativePhase="";
    private volatile String lastNativePhase="NO_NATIVE_STAGE_OBSERVED";
    String nativePhase(){return nativePhase;}
    private String lastSnapshot = "{}";
    private final long probeStartedMs = SystemClock.elapsedRealtime();
    interface Commit { void save(AtomicFile file,byte[] bytes) throws java.io.IOException; }
    private final Commit commit;

    PilotJournal(Context context) {
        this(new File(context.getFilesDir(), "pilot-run"),PilotJournal::save);
    }
    PilotJournal(File directory,Commit commit) {
        this.directory=directory;
        this.commit=commit;
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Journal unavailable");
    }
    File directory() { return directory; }
    JSONObject readPrevious(){
        try(java.io.FileInputStream in=new AtomicFile(new File(directory,"player-pilot-summary.json")).openRead()){
            if(in.getChannel().size()>2_000_000)return null;
            java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream();
            byte[] buffer=new byte[8192];
            for(int n;(n=in.read(buffer))!=-1;){
                if(out.size()+n>2_000_000)return null;
                out.write(buffer,0,n);
            }
            return new JSONObject(out.toString("UTF-8"));
        }catch(Exception ignored){return null;}
    }
    File events() { return new File(directory, "player-pilot-events.log"); }
    private void checkActive() {
        if (!finished && deadline>0 && PilotDeadline.expired(false,SystemClock.elapsedRealtime(),deadline))
            abort("WATCHDOG_TIMEOUT");
        if (finished) throw new IllegalStateException("Pilot worker already stopped");
    }
    synchronized void stage(String name, long timeoutMs) {
        checkActive();
        stage = name;
        deadline = PilotDeadline.after(SystemClock.elapsedRealtime(),timeoutMs);
        event(name);
        nativeOuterDeadline=name.startsWith("RUST ARM ")?deadline:0;
        nativeOffset=events().length();
        nativePhase="";
        // A process may exit between two arm snapshots. Persist its exact last
        // stage without publishing the result before the Surface is retired.
        try { snapshot(new JSONObject(lastSnapshot)); }
        catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
    }
    synchronized void event(String text) {
        try (FileOutputStream stream = new FileOutputStream(events(), true)) {
            stream.write((SystemClock.elapsedRealtime()+" "+text+"\n").getBytes(StandardCharsets.UTF_8));
            stream.getFD().sync();
        } catch (Exception e) { android.util.Log.e("GrandVisorPlayerPilot","Journal event failed",e); }
    }
    synchronized void snapshot(JSONObject report) {
        checkActive();
        try {
            JSONObject pending=new JSONObject(report.toString());
            pending.put("probeElapsedMs",SystemClock.elapsedRealtime()-probeStartedMs).put("lastStage",stage);
            pending.put("result","IN_PROGRESS");
            lastSnapshot=pending.toString();
            write(lastSnapshot);
        } catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
    }

    static void save(AtomicFile file,byte[] bytes) throws java.io.IOException {
        FileOutputStream out=file.startWrite();
        try {
            out.write(bytes);
            out.getFD().sync();
            file.finishWrite(out);
        } catch (java.io.IOException | RuntimeException failure) {
            file.failWrite(out);
            throw failure;
        }
    }

    private void write(String json) {
        AtomicFile file = new AtomicFile(new File(directory,"player-pilot-summary.json"));
        byte[] expected=json.getBytes(StandardCharsets.UTF_8);
        if (expected.length>2_000_000) throw new IllegalStateException("Pilot report too large");
        try {
            commit.save(file,expected);
            // AtomicFile can log a failed rename instead of throwing. Verify the
            // actual committed bytes, including the tail, before reporting success.
            try (java.io.FileInputStream input=file.openRead()) {
                byte[] chunk=new byte[8192];
                int offset=0;
                for (int n;(n=input.read(chunk))!=-1;) {
                    if (offset+n>expected.length) throw new java.io.IOException("Unexpected report tail");
                    for (int i=0;i<n;i++) if (chunk[i]!=expected[offset+i])
                        throw new java.io.IOException("Report readback mismatch");
                    offset+=n;
                }
                if (offset!=expected.length) throw new java.io.IOException("Truncated report");
            }
        } catch(java.io.IOException error) { throw new IllegalStateException("Pilot journal unavailable",error); }
    }
    synchronized boolean stopIfExpired(long now) {
        // Never refresh an unchanged phase or extend the outer arm budget.
        // Read only complete new lines, so an interrupted append cannot
        // accidentally grant another deadline or reuse a previous arm.
        if(!finished&&nativeOuterDeadline>0&&now<deadline){
            try(RandomAccessFile file=new RandomAccessFile(events(),"r")){
                if(file.length()-nativeOffset<=8192){
                    file.seek(nativeOffset);
                    while(file.getFilePointer()<file.length()){
                        long start=file.getFilePointer();
                        String line=file.readLine();
                        long end=file.getFilePointer();
                        file.seek(end-1);
                        if(file.read()!='\n'){nativeOffset=start;break;}
                        nativeOffset=end;
                        if(line!=null&&line.startsWith("native elapsedMs=")){
                            String phase=line.substring(line.lastIndexOf(' ')+1);
                            if(!phase.equals(nativePhase)&&PilotDeadline.nativeBudget(phase)>0){
                                nativePhase=phase;
                                lastNativePhase=phase;
                                deadline=PilotDeadline.boundedStage(now,nativeOuterDeadline,phase);
                            }
                        }
                    }
                }
            }catch(Exception ignored){} // Outer watchdog remains armed.
        }
        if(!PilotDeadline.expired(finished,now,deadline))return false;
        abort("WATCHDOG_TIMEOUT");
        return true;
    }
    synchronized void abort(String reason) {
        if(finished)return;
        finished=true;
        event(reason+" stage="+stage);
        try {
            JSONObject partial=new JSONObject(lastSnapshot);
            if(partial.has("reason"))partial.put("priorReason",partial.optString("reason"));
            partial.put("result","INCOMPLETE").put("reason",reason).put("lastStage",stage).put("lastNativeStage",lastNativePhase);
            partial.put("probeElapsedMs",SystemClock.elapsedRealtime()-probeStartedMs);
            write(partial.toString());
        }catch(Exception failure){android.util.Log.e("GrandVisorPlayerPilot","Could not persist interruption",failure);}
    }
    synchronized void complete(JSONObject report) {
        checkActive();
        String result=report.optString("result");
        if (!"COMPLETE_SCREEN_ONLY".equals(result) && !"INCOMPLETE_OR_UNQUALIFIED".equals(result))
            throw new IllegalStateException("Missing Pilot result");
        if (!"REPORT_PUBLICATION".equals(stage) || !report.optBoolean("surfaceReleased"))
            throw new IllegalStateException("Pilot output not retired");
        try {
            report.put("stage","CAMPAIGN_COMPLETE").put("lastStage",stage).put("lastNativeStage",lastNativePhase)
                .put("probeElapsedMs",SystemClock.elapsedRealtime()-probeStartedMs);
        } catch (org.json.JSONException error) { throw new IllegalStateException(error); }
        write(report.toString());
        // Preserve expiry if storage blocked the watchdog past this stage.
        checkActive();
        event("CAMPAIGN_COMPLETE");
        finished=true;
    }
}

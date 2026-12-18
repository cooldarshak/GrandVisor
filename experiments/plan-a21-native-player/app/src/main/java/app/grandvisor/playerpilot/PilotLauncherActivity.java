package app.grandvisor.playerpilot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;

/** Remains outside the playback process. Can export the last partial result
 * even if a blocked codec had to be retired by the worker watchdog. */
public final class PilotLauncherActivity extends Activity {
    private TextView status;
    private Button run,resume,export;
    private int refreshGeneration;
    private boolean exporting;
    private static final int EXPORT=22;
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        android.widget.ScrollView scroll=new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        int pad=PilotUi.dp(this,16);root.setPadding(pad,pad,pad,pad);
        TextView title=new TextView(this);title.setText("GrandVisor A2.2 Player Pilot");title.setTextSize(22);root.addView(title);
        run=new Button(this);run.setText("Run new benchmark");root.addView(run);
        resume=new Button(this);resume.setText("Resume incomplete benchmark");root.addView(resume);
        export=new Button(this);export.setText("Export last benchmark ZIP");root.addView(export);
        status=new TextView(this);status.setTextSize(16);root.addView(status);
        for(Button button:new Button[]{run,resume,export}){
            button.setMinHeight(PilotUi.dp(this,56));button.setFocusable(true);
        }
        run.setOnClickListener(v->launch(false));
        resume.setOnClickListener(v->launch(true));
        export.setOnClickListener(v->{
            Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"GrandVisor-A22-Player-Pilot.zip");
            startActivityForResult(intent,EXPORT);
        });
        scroll.addView(root);PilotUi.install(this,scroll);
        run.requestFocus();
    }
    @androidx.annotation.OptIn(markerClass=androidx.media3.common.util.UnstableApi.class)
    private void launch(boolean continuing){
        run.setEnabled(false);resume.setEnabled(false);export.setEnabled(false);
        refreshGeneration++;
        startActivityForResult(new Intent(this,PilotActivity.class).putExtra("resume",continuing),23);
    }
    @Override protected void onResume(){
        super.onResume();
        refresh("");
    }
    private void refresh(String prefix){
        run.setEnabled(!exporting);resume.setEnabled(false);
        File current=new File(getFilesDir(),"pilot-run");
        File history=new File(getFilesDir(),"pilot-history");
        export.setEnabled(!exporting&&(current.isDirectory()||history.isDirectory()));
        status.setText(prefix+"Ready. Checking previous benchmark...");
        int generation=++refreshGeneration;
        new Thread(()->{
            org.json.JSONObject prior=null;boolean eligible=false;
            try{
                File report=new File(current,"player-pilot-summary.json");
                if(report.isFile())try(InputStream in=new android.util.AtomicFile(report).openRead()){
                    prior=new org.json.JSONObject(PilotExport.readReport(in));
                }
                eligible=PilotResume.eligible(prior,PilotIdentity.read(this));
            }catch(Exception ignored){}
            final boolean canResume=eligible;
            final String disposition=prior==null?"": " Last result: "+prior.optString("result")+" "+prior.optString("reason");
            final String message=prior==null&&!current.isDirectory()?"Ready for a new synthetic Media3 / Rust benchmark."
                :canResume?"A compatible incomplete benchmark can be resumed."
                :"Previous report cannot be resumed. Run new benchmark; previous diagnostics are preserved.";
            runOnUiThread(()->{if(generation!=refreshGeneration||isFinishing()||isDestroyed())return;
                resume.setEnabled(!exporting&&canResume);if(!exporting)status.setText(prefix+message+disposition);});
        },"pilot-checkpoint-check").start();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==23){
            String outcome=result==RESULT_OK&&data!=null?data.getStringExtra("benchmarkResult"):null;
            String message="COMPLETE_SCREEN_ONLY".equals(outcome)?"Player pilot benchmark complete":
                outcome!=null?"Player pilot finished; some comparisons unqualified":"Player pilot benchmark failed or was interrupted";
            android.widget.Toast.makeText(this,message,android.widget.Toast.LENGTH_LONG).show();
            refresh(message+" · ");return;
        }
        if(request!=EXPORT||result!=RESULT_OK||data==null||data.getData()==null)return;
        exporting=true;refreshGeneration++;
        run.setEnabled(false);resume.setEnabled(false);export.setEnabled(false);
        status.setText("Exporting benchmark ZIP...");
        new Thread(()->{
            String message;
            try {
                OutputStream out=getContentResolver().openOutputStream(data.getData());
                if(out==null)throw new java.io.IOException("Cannot open export");
                byte[] expected=PilotExport.publish(getFilesDir(),out);
                try(InputStream in=getContentResolver().openInputStream(data.getData())){
                    message=in==null?"ZIP written. Verification unavailable.":
                        PilotExport.matches(in,expected)?"Benchmark ZIP exported and verified.":
                        "ZIP verification failed. Your private report is still saved.";
                } catch(java.io.IOException | SecurityException blocked) {
                    message="ZIP written. Verification unavailable.";
                }
            }catch(Exception error){message="Export failed ("+error.getClass().getSimpleName()+").";}
            String resultMessage=message;
            runOnUiThread(()->{
                if(isDestroyed())return;
                exporting=false;
                run.setEnabled(true);export.setEnabled(true);
                refresh(resultMessage+"· ");
            });
        },"pilot-export").start();
    }
}

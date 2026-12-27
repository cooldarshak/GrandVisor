package app.grandvisor.a7;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Phone and TV entry point. The export contains only this run's lab-generated events. */
public final class LabHome extends Activity {
    private TextView notes;
    private Button save;
    private String report;
    private static final int RUN=7;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll=new ScrollView(this);
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad=Math.round(24*getResources().getDisplayMetrics().density);
        box.setPadding(pad,pad,pad,pad);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title=new TextView(this);
        title.setText("GrandVisor  /  A7 camera lab");
        title.setTextSize(24);
        box.addView(title);
        notes=new TextView(this);
        notes.setTextSize(16);
        notes.setPadding(0,pad,0,pad);
        notes.setText("Choose 36 network changes (about 3 minutes) or 72 camera changes (about 5 minutes). Keep the app open. "+
            "You will see moving test patterns and hear a steady tone. Set a comfortable volume first. "+
            "This test uses generated video and a local connection on this device. No F1 account is needed.");
        box.addView(notes);
        save=new Button(this);
        save.setText("Save results to Downloads");
        save.setVisibility(Button.GONE);
        save.setOnClickListener(v->save());
        box.addView(save);
        Button start=new Button(this);
        start.setText("Run camera tests");
        Button network=new Button(this);
        network.setText("Run network tests");
        network.setOnClickListener(v->runCases(true));
        start.setOnClickListener(v->runCases(false));
        box.addView(network);
        box.addView(start);
        scroll.addView(box);
        setContentView(scroll);
        if(state!=null && state.getString("report")!=null) show(state.getString("report"));
        else network.requestFocus();
    }

    private void runCases(boolean network) {
        boolean tv=(getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
                == Configuration.UI_MODE_TYPE_TELEVISION;
        boolean low=getSystemService(android.app.ActivityManager.class).isLowRamDevice();
        startActivityForResult(new Intent(this,PreviewScreen.class)
            .putExtra("switches",true).putExtra("delivery",network).putExtra("report",true)
            .putExtra("profile",tv?(low?"tv-lowram":"tv"):"phone"),RUN);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("report",report);
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=RUN || result!=RESULT_OK || data==null) return;
        show(data.getStringExtra("report"));
    }
    private void show(String data) {
        report=data;
        int[] hits=new int[3], attempts=new int[3];
        int failures=0, gaps=0;
        boolean network=data.contains("BEGIN mode=whole96 ");
        for(String line:data.split("\n")) {
            if(line.startsWith("FAIL ")) failures++;
            if(line.startsWith("END ") && (field(line,"gapUs")>100000 || field(line,"stalls")!=0 ||
                    field(line,"underruns")!=0 || field(line,"decoders")!=1 || field(line,"errors")!=0 ||
                    field(line,"jumps")!=0 || field(line,"releases")!=0 || field(line,"drops")!=0 ||
                    field(line,"tracks")!=1 || field(line,"flushes")!=0 || field(line,"headGapUs")>100000)) gaps++;
            if(!line.startsWith("ROW ")) continue;
            int idx=line.contains("mode=deadline96 ") || line.contains("mode=whole96 ")?0:
                    line.contains("mode=transfer96 ") || line.contains("mode=prefix96 ")?1:
                    (line.contains("mode=tight96 ") || line.contains("mode=moving ")&&line.contains("resident=true "))?2:-1;
            if(idx<0) continue;
            attempts[idx]++;
            if(field(line,"motionUs")<700000) hits[idx]++;
        }
        if(network) notes.setText(String.format(Locale.ROOT,
            "Motion under 700 ms\nFull response    %d / 12\nEarly delivery    %d / 12\nLate decision    %d / 12\n"+
            "Cases with continuity warnings    %d\nFailed cases    %d\n"+
            "Synthetic local network. Includes deliberately late and early selections.",
            hits[0],hits[1],hits[2],gaps,failures));
        else notes.setText(String.format(Locale.ROOT,
            "Motion under 700 ms\nFresh, local bytes    %d / 12\nFresh, delayed HTTP    %d / 12\n"+
            "Already moving    %d / %d\n\nCases with continuity warnings    %d\nFailed cases    %d\n"+
            "Save the full report for control, timing and quality results.",
            hits[0],hits[1],hits[2],attempts[2],gaps,failures));
        save.setVisibility(Button.VISIBLE);
        save.setEnabled(true);
        save.setText("Save results to Downloads");
        save.requestFocus();
    }
    private static long field(String line,String name) {
        int i=line.indexOf(" "+name+"=")+name.length()+2;
        int end=line.indexOf(' ',i);
        return Long.parseLong(line.substring(i,end<0?line.length():end));
    }
    private void save() {
        save.setEnabled(false);
        String name="GrandVisor-A7-"+System.currentTimeMillis()+".txt";
        String snapshot=report;
        new Thread(()->{
            Uri out=null;
            try {
                ContentValues meta=new ContentValues();
                meta.put(MediaStore.Downloads.DISPLAY_NAME,name);
                meta.put(MediaStore.Downloads.MIME_TYPE,"text/plain");
                meta.put(MediaStore.Downloads.IS_PENDING,1);
                out=getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,meta);
                if(out==null) throw new java.io.IOException();
                try(OutputStream stream=getContentResolver().openOutputStream(out)) {
                    if(stream==null) throw new java.io.IOException();
                    stream.write(snapshot.getBytes(StandardCharsets.UTF_8));
                }
                meta.clear();
                meta.put(MediaStore.Downloads.IS_PENDING,0);
                if(getContentResolver().update(out,meta,null,null)!=1) throw new java.io.IOException();
                runOnUiThread(()->save.setText("Saved in Downloads / "+name));
            } catch(Exception ex) {
                if(out!=null) {
                    try { getContentResolver().delete(out,null,null); } catch(RuntimeException ignored) {}
                }
                runOnUiThread(()->{ save.setText("Save failed. Try again"); save.setEnabled(true); });
            }
        },"a7-export").start();
    }
}

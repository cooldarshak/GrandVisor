package app.grandvisor.playerpilot;

import android.graphics.Insets;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ScrollView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=36)
public class PilotLauncherUiTest {
    private Button find(View v,String label){
        if(v instanceof Button && label.equals(((Button)v).getText().toString()))return (Button)v;
        if(v instanceof ViewGroup){
            ViewGroup g=(ViewGroup)v;
            for(int i=0;i<g.getChildCount();i++){
                Button b=find(g.getChildAt(i),label);if(b!=null)return b;
            }
        }
        return null;
    }
    @Test public void exportedZipRetainsMalformedAndArchivedLogs() throws Exception {
        java.io.File folder=java.nio.file.Files.createTempDirectory("pilot-export-test").toFile();
        java.io.File current=new java.io.File(folder,"pilot-run");assertTrue(current.mkdir());
        java.nio.file.Files.writeString(new java.io.File(current,"player-pilot-summary.json").toPath(),"{bad");
        java.nio.file.Files.writeString(new java.io.File(current,"player-pilot-events.log").toPath(),"previous events");
        PilotArchive.rotate(folder);assertTrue(current.mkdir());
        java.nio.file.Files.writeString(new java.io.File(current,"player-pilot-summary.json").toPath(),"{bad current");
        java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();
        PilotExport.write(folder,output);
        java.util.Map<String,String> entries=new java.util.HashMap<>();
        try(var zip=new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(output.toByteArray()))){
            for(java.util.zip.ZipEntry e;(e=zip.getNextEntry())!=null;)entries.put(e.getName(),new String(zip.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));
        }
        assertEquals("{bad current",entries.get("player-pilot-summary.json"));
        assertTrue(entries.containsKey("player-pilot-errors.log"));
        assertTrue(entries.entrySet().stream().anyMatch(e->e.getKey().startsWith("history/")&&e.getValue().equals("previous events")));
    }
    @Test public void newBenchmarkIsExplicitAndRejectsEmptyCheckpoint() throws Exception{
        android.content.Context context=org.robolectric.RuntimeEnvironment.getApplication();
        java.io.File current=new java.io.File(context.getFilesDir(),"pilot-run");
        current.mkdirs();
        java.nio.file.Files.writeString(new java.io.File(current,"player-pilot-summary.json").toPath(),
            "{\"result\":\"INCOMPLETE\",\"reason\":\"RESUME_IDENTITY_MISMATCH\"}");
        try(var controller=Robolectric.buildActivity(PilotLauncherActivity.class).create().start().resume()){
            PilotLauncherActivity activity=controller.get();
            View content=activity.findViewById(android.R.id.content);
            Button run=find(content,"Run new benchmark"), resume=find(content,"Resume incomplete benchmark");
            assertTrue(run.isEnabled());assertFalse(resume.isEnabled());
            assertTrue(run.performClick());
            android.content.Intent intent=org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(intent);
            assertEquals("app.grandvisor.playerpilot.PilotActivity",intent.getComponent().getClassName());
            assertFalse(intent.getBooleanExtra("resume",true));
        }
    }
    @Test public void firstActionIsVisibleBelowSafeInsetsInPortraitAndLandscape(){
        try(var controller=Robolectric.buildActivity(PilotLauncherActivity.class).create().start().resume()){
            PilotLauncherActivity activity=controller.get();
            ViewGroup container=activity.findViewById(android.R.id.content);
            ScrollView scroll=(ScrollView)container.getChildAt(0);
            Button run=find(scroll,"Run new benchmark");
            Button resume=find(scroll,"Resume incomplete benchmark");
            Button export=find(scroll,"Export last benchmark ZIP");
            assertNotNull(run);assertNotNull(resume);assertNotNull(export);
            assertTrue(run.isEnabled());assertFalse(resume.isEnabled());
            assertTrue(run.isFocusable());assertTrue(resume.isFocusable());assertTrue(export.isFocusable());
            assertNull(activity.getActionBar());
            for(int[] size:new int[][]{{480,900},{900,480},{360,260}}){
                scroll.dispatchApplyWindowInsets(new WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.systemBars(),Insets.of(0,70,0,30)).build());
                scroll.measure(View.MeasureSpec.makeMeasureSpec(size[0],View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(size[1],View.MeasureSpec.EXACTLY));
                scroll.layout(0,0,size[0],size[1]);
                assertEquals(70,scroll.getPaddingTop());
                assertEquals(30,scroll.getPaddingBottom());
                assertTrue(run.getTop()>=0);assertTrue(run.getHeight()>0);
                scroll.scrollTo(0,0);
                int top=((View)run.getParent()).getTop()+run.getTop()-scroll.getScrollY();
                assertTrue("Run top="+top+" in "+size[0]+"x"+size[1],top>=70);
                assertTrue("Run must intersect safe viewport",top<size[1]-30);
                assertTrue(run.getBottom()<=resume.getTop());
            }
        }
    }
}

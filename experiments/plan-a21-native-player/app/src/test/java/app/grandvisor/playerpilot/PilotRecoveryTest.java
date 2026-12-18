package app.grandvisor.playerpilot;
import org.json.*;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class PilotRecoveryTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    private JSONObject identity() throws Exception {
        return new JSONObject().put("sourceSha","a".repeat(40)).put("apkSha256","b".repeat(64))
            .put("device","phone").put("sdk",36).put("abi","arm64-v8a").put("scope","synthetic");
    }
    private JSONObject arm(boolean nativeArm)throws Exception{
        return new JSONObject().put("arm",nativeArm?"B_RUST_NDK":"A_MEDIA3").put("result","OBSERVED")
            .put("fixture","single-feed-motion.mp4").put("fixtureSha256","c".repeat(64))
            .put("codecActual","hardware").put("codecRequested","hardware").put("originProcessPid",12)
            .put("pairIndex",0).put("thermalStart",1).put("thermalEnd",1).put("elapsedMs",4000)
            .put("processCpuMs",800).put("firstTextureUpdateMs",100);
    }
    @Test public void missingIdentityEmptyAndUnmatchedReportsCannotResume() throws Exception{
        JSONObject current=identity();
        assertFalse(PilotResume.eligible(null,current));
        assertFalse(PilotResume.eligible(new JSONObject("{\"result\":\"INCOMPLETE\",\"reason\":\"RESUME_IDENTITY_MISMATCH\"}"),current));
        JSONObject prior=identity().put("result","INCOMPLETE").put("arms",new JSONArray());
        assertFalse(PilotResume.eligible(prior,current));
        prior.getJSONArray("arms").put(arm(false));
        assertFalse(PilotResume.eligible(prior,current));
        prior.getJSONArray("arms").put(arm(true));
        assertTrue(PilotResume.eligible(prior,current));
        assertFalse(PilotResume.eligible(prior,identity().put("apkSha256","d".repeat(64))));
        prior.put("result","COMPLETE_SCREEN_ONLY");
        assertFalse(PilotResume.eligible(prior,current));
    }
    @Test public void archivesPreservePriorRunAndNeverOverwrite() throws Exception{
        File files=temp.newFolder();
        PilotArchive.rotate(files);
        for(int i=0;i<2;i++){
            File current=new File(files,"pilot-run");assertTrue(current.mkdir());
            Files.writeString(new File(current,"player-pilot-summary.json").toPath(),"report"+i);
            Files.writeString(new File(current,"player-pilot-events.log").toPath(),"events"+i);
            PilotArchive.rotate(files);assertFalse(current.exists());
        }
        File[] runs=new File(files,"pilot-history").listFiles();
        assertNotNull(runs);assertEquals(2,runs.length);
        java.util.Set<String> reports=new java.util.HashSet<>();
        for(File run:runs)reports.add(Files.readString(new File(run,"player-pilot-summary.json").toPath()));
        assertEquals(java.util.Set.of("report0","report1"),reports);
    }
}

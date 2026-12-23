package app.grandvisor.playerpilot;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
public final class PilotComparisonTest {
    private JSONObject row(boolean nativeArm) throws Exception {
        return new JSONObject().put("arm",nativeArm?"B_RUST_NDK":"A_MEDIA3").put("result","OBSERVED")
            .put("fixture","synthetic").put("fixtureSha256","fixture-hash").put("codecActual","hardware")
            .put("thermalStart",1).put("thermalEnd",1).put("elapsedMs",4000)
            .put("processCpuMs",nativeArm?800:1200).put("firstTextureUpdateMs",nativeArm?100:250);
    }
    @Test public void balancedOrderProducesSameMatchedScore() throws Exception {
        for(boolean reversed:new boolean[]{false,true}) {
            JSONObject score=PilotComparison.compare(new JSONArray().put(row(reversed)).put(row(!reversed))).getJSONObject(0);
            assertEquals("MATCHED_SCREEN_ONLY",score.getString("status"));
            assertEquals(-150,score.getLong("firstTextureUpdateDeltaMs"));
            assertEquals(-10d,score.getDouble("cpuPercentagePointDelta"),0.001);
            assertEquals("UNVERIFIED",score.getString("physicalPresentation"));
        }
    }
    @Test public void resumeRequiresSameIdentityAndWholeMatchedPair() throws Exception {
        JSONObject identity=new JSONObject().put("sourceSha","a".repeat(40)).put("apkSha256","b".repeat(64))
            .put("device","phone").put("sdk",31).put("abi","arm64-v8a").put("scope","synthetic");
        assertTrue(PilotResume.sameIdentity(identity,new JSONObject(identity.toString())));
        assertFalse(PilotResume.sameIdentity(identity,new JSONObject(identity.toString()).put("sdk",32)));
        JSONObject a=row(false).put("codecRequested","hardware").put("originProcessPid",123).put("pairIndex",0);
        JSONObject b=row(true).put("codecRequested","hardware").put("originProcessPid",123).put("pairIndex",0);
        JSONObject prior=identity.put("arms",new JSONArray().put(a));
        assertNull(PilotResume.pair(prior,"synthetic","fixture-hash","hardware",0,false));
        prior.put("arms",new JSONArray().put(a).put(b));
        assertNotNull(PilotResume.pair(prior,"synthetic","fixture-hash","hardware",0,false));
        assertNull(PilotResume.pair(prior,"synthetic","fixture-hash","hardware",0,true));
        assertNull(PilotResume.pair(prior,"synthetic","fixture-hash","other",0,false));
        b.put("originProcessPid",124);
        assertNull(PilotResume.pair(prior,"synthetic","fixture-hash","hardware",0,false));
    }
    @Test public void missingThermalReadingCannotStandInForZero() throws Exception {
        JSONArray arms=new JSONArray();
        for(boolean nativeArm:new boolean[]{false,true})
            arms.put(row(nativeArm).put("thermalStart",0).put("thermalEnd",0));
        assertEquals("MATCHED_SCREEN_ONLY",PilotComparison.compare(arms).getJSONObject(0).getString("status"));
        for(int i=0;i<2;i++)for(String key:new String[]{"thermalStart","thermalEnd"}) {
            JSONObject arm=arms.getJSONObject(i);
            arm.remove(key);
            JSONObject pair=PilotComparison.compare(arms).getJSONObject(0);
            assertEquals("UNVERIFIED",pair.getString("status"));
            assertFalse(pair.has("cpuPercentagePointDelta"));
            arm.put(key,0);
        }
    }
    @Test public void invalidEvidenceNeverGetsScore() throws Exception {
        for(JSONObject bad:new JSONObject[]{row(true).put("thermalEnd",2),row(true).put("codecActual","other"),
            row(true).put("result","UNVERIFIED_TEXTURE_OR_CODEC"),row(true).put("fixtureSha256","other"),
            row(true).put("firstTextureUpdateMs",-1),row(true).put("arm","A_MEDIA3")}) {
            JSONObject score=PilotComparison.compare(new JSONArray().put(row(false)).put(bad)).getJSONObject(0);
            assertEquals("UNVERIFIED",score.getString("status"));
            assertFalse(score.has("cpuPercentagePointDelta"));
        }
        assertEquals(0,PilotComparison.compare(new JSONArray().put(row(false))).length());
    }
}

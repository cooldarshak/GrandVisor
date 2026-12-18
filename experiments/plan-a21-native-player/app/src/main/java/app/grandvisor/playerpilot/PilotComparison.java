package app.grandvisor.playerpilot;

import org.json.JSONArray;
import org.json.JSONObject;

final class PilotComparison {
    private PilotComparison(){}
    /** Balanced consecutive pairs only; never claim a score for unmatched,
     * failed, under-rendered or thermally changed arms. */
    static JSONArray compare(JSONArray rows) throws Exception {
        JSONArray result=new JSONArray();
        for(int i=0;i+1<rows.length();i+=2) {
            JSONObject left=rows.getJSONObject(i), right=rows.getJSONObject(i+1);
            JSONObject a="A_MEDIA3".equals(left.optString("arm"))?left:right;
            JSONObject b=a==left?right:left;
            boolean qualified="A_MEDIA3".equals(a.optString("arm")) &&
                "B_RUST_NDK".equals(b.optString("arm")) &&
                "OBSERVED".equals(a.optString("result")) && "OBSERVED".equals(b.optString("result")) &&
                !a.optString("fixtureSha256").isEmpty() &&
                a.optString("fixtureSha256").equals(b.optString("fixtureSha256")) &&
                !a.optString("codecActual").isEmpty() &&
                a.optString("codecActual").equals(b.optString("codecActual")) &&
                a.optInt("thermalStart",-1)>=0 &&
                a.optInt("thermalStart") == a.optInt("thermalEnd") &&
                a.optInt("thermalStart") == b.optInt("thermalStart") &&
                b.optInt("thermalStart") == b.optInt("thermalEnd") &&
                a.optLong("elapsedMs")>0 && b.optLong("elapsedMs")>0 &&
                a.optLong("firstTextureUpdateMs",-1)>=0 && b.optLong("firstTextureUpdateMs",-1)>=0 &&
                a.optLong("processCpuMs",-1)>=0 && b.optLong("processCpuMs",-1)>=0;
            JSONObject pair=new JSONObject().put("fixture",left.optString("fixture"))
                .put("status",qualified?"MATCHED_SCREEN_ONLY":"UNVERIFIED")
                .put("physicalPresentation","UNVERIFIED");
            if(qualified)pair.put("firstTextureUpdateDeltaMs",b.getLong("firstTextureUpdateMs")-a.getLong("firstTextureUpdateMs"))
                .put("cpuPercentagePointDelta",100d*b.getLong("processCpuMs")/b.getLong("elapsedMs")-
                    100d*a.getLong("processCpuMs")/a.getLong("elapsedMs"));
            result.put(pair);
        }
        return result;
    }
}

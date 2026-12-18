package app.grandvisor.playerpilot;

import org.json.JSONArray;
import org.json.JSONObject;

/** Retain complete matched pairs only; a failed or interrupted arm never
 * becomes the control half of a new process's pair. */
final class PilotResume {
    private PilotResume(){}
    static boolean sameIdentity(JSONObject old,JSONObject current){
        if(old==null||current==null)return false;
        for(String key:new String[]{"sourceSha","apkSha256","device","sdk","abi","scope"}){
            if(old.isNull(key)||current.isNull(key)||!old.optString(key).equals(current.optString(key)))return false;
        }
        return current.optString("sourceSha").matches("[0-9a-f]{40}")&&
            current.optString("apkSha256").matches("[0-9a-f]{64}");
    }
    static boolean eligible(JSONObject prior,JSONObject identity){
        if(!sameIdentity(prior,identity))return false;
        String result=prior.optString("result");
        if(!java.util.Arrays.asList("IN_PROGRESS","INCOMPLETE","INCOMPLETE_OR_UNQUALIFIED").contains(result))return false;
        try {
            JSONArray arms=prior.optJSONArray("arms");
            if(arms==null)return false;
            for(int i=0;i<arms.length();i++){
                JSONObject row=arms.optJSONObject(i);
                if(row==null)continue;
                String fixture=row.optString("fixture"),sha=row.optString("fixtureSha256"),codec=row.optString("codecRequested");
                int index=row.optInt("pairIndex",-1);
                if(!java.util.Arrays.asList("single-feed-motion.mp4","synthetic-hevc-50fps.mp4").contains(fixture)||
                    !sha.matches("[0-9a-f]{64}")||codec.isEmpty()||index<0||index>2)continue;
                if(pair(prior,fixture,sha,codec,index,index==1)!=null)return true;
            }
        }catch(Exception ignored){}
        return false;
    }
    static JSONArray pair(JSONObject prior,String fixture,String sha,String codec,int pairIndex,boolean nativeFirst)throws Exception{
        JSONArray old=prior==null?null:prior.optJSONArray("arms");
        if(old==null)return null;
        JSONArray arms=new JSONArray();
        for(int i=0;i<old.length();i++){
            JSONObject row=old.optJSONObject(i);
            if(row!=null&&fixture.equals(row.optString("fixture"))&&row.optInt("pairIndex",-1)==pairIndex)
                arms.put(row);
        }
        if(arms.length()!=2)return null;
        JSONObject first=arms.getJSONObject(0),second=arms.getJSONObject(1);
        if(!(nativeFirst?"B_RUST_NDK":"A_MEDIA3").equals(first.optString("arm"))||
            !(nativeFirst?"A_MEDIA3":"B_RUST_NDK").equals(second.optString("arm")))return null;
        for(JSONObject arm:new JSONObject[]{first,second}){
            if(!sha.equals(arm.optString("fixtureSha256"))||!codec.equals(arm.optString("codecActual"))||
                !codec.equals(arm.optString("codecRequested"))||arm.optInt("originProcessPid",-1)<=0)return null;
        }
        if(first.optInt("originProcessPid")!=second.optInt("originProcessPid"))return null;
        return "MATCHED_SCREEN_ONLY".equals(PilotComparison.compare(arms).getJSONObject(0).optString("status"))?arms:null;
    }
}

package app.grandvisor.playerpilot;
import android.content.Context;
import android.os.Build;
import org.json.JSONObject;
import java.io.FileInputStream;
import java.security.MessageDigest;

final class PilotIdentity {
    private PilotIdentity(){}
    static JSONObject base() throws Exception {
        return new JSONObject().put("device",Build.FINGERPRINT).put("sdk",Build.VERSION.SDK_INT)
            .put("abi",Build.SUPPORTED_ABIS.length>0?Build.SUPPORTED_ABIS[0]:"UNKNOWN")
            .put("sourceSha",BuildConfig.SOURCE_SHA)
            .put("scope","SYNTHETIC_AVC_AND_HEVC_VIDEO_ONLY_TEXTURE_UPDATE")
            .put("physicalPresentation","UNVERIFIED").put("promotion","NONE");
    }
    static JSONObject read(Context context) throws Exception {
        JSONObject result=base();
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try(FileInputStream in=new FileInputStream(context.getApplicationInfo().sourceDir)){
            byte[] bytes=new byte[65536];int n;
            while((n=in.read(bytes))!=-1)digest.update(bytes,0,n);
        }
        StringBuilder text=new StringBuilder();
        for(byte b:digest.digest())text.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
        return result.put("apkSha256",text.toString());
    }
}

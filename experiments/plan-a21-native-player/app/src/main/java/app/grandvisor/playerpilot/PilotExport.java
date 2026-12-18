package app.grandvisor.playerpilot;

import android.util.AtomicFile;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class PilotExport {
    private PilotExport(){}
    static String readReport(InputStream in)throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] bytes=new byte[8192];int n;
        while((n=in.read(bytes))!=-1){
            if(out.size()+n>2_000_000)throw new IOException("Report too large");
            out.write(bytes,0,n);
        }
        return out.toString("UTF-8");
    }
    private static void entry(ZipOutputStream zip,String name,String text)throws IOException {
        zip.putNextEntry(new ZipEntry(name));zip.write(text.getBytes(StandardCharsets.UTF_8));zip.closeEntry();
    }
    private static boolean exists(File file){return file.isFile()||new File(file.getPath()+".bak").isFile();}
    private static void copy(ZipOutputStream zip,File directory,String prefix)throws IOException{
        for(String name:new String[]{"player-pilot-summary.json","player-pilot-events.log"}){
            File file=new File(directory,name);
            if(!exists(file))continue;
            try(InputStream in=name.endsWith(".json")?new AtomicFile(file).openRead():new FileInputStream(file)){
                zip.putNextEntry(new ZipEntry(prefix+name));
                byte[] bytes=new byte[8192];int n;
                while((n=in.read(bytes))!=-1)zip.write(bytes,0,n);
                zip.closeEntry();
            }
        }
    }
    private static java.security.MessageDigest digest() {
        try { return java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    // ZipOutputStream.close writes the central directory. Hash that as well,
    // then reopen the exact user-selected destination to confirm it survived.
    static byte[] publish(File files,OutputStream output)throws IOException {
        java.security.MessageDigest hash=digest();
        write(files,new java.security.DigestOutputStream(output,hash));
        return hash.digest();
    }

    static boolean matches(InputStream input,byte[] expected)throws IOException {
        java.security.MessageDigest hash=digest();
        byte[] block=new byte[8192];
        for(int count;(count=input.read(block))!=-1;) hash.update(block,0,count);
        return java.security.MessageDigest.isEqual(hash.digest(),expected);
    }

    static void write(File files,OutputStream output)throws IOException {
        try(ZipOutputStream zip=new ZipOutputStream(output)){
            File directory=new File(files,"pilot-run");
            File summary=new File(directory,"player-pilot-summary.json");
            JSONObject report=null;
            if(exists(summary)){
                try(InputStream in=new AtomicFile(summary).openRead()){
                    report=new JSONObject(readReport(in));
                }catch(Exception malformed){
                    entry(zip,"player-pilot-errors.log","Unreadable or malformed report; raw file retained");
                }
            }
            if(report!=null){
                entry(zip,"player-pilot-errors.log","result="+report.optString("result")+"\nreason="+report.optString("reason","NO_REASON_RECORDED")+"\nlastStage="+report.optString("lastStage",report.optString("stage","UNKNOWN"))+"\nlastNativeStage="+report.optString("lastNativeStage","NO_NATIVE_STAGE_OBSERVED")+"\n");
                entry(zip,"player-pilot-arms.json",report.optJSONArray("arms")==null?"[]":report.optJSONArray("arms").toString());
                JSONObject device=new JSONObject(),build=new JSONObject();
                try{
                    for(String key:new String[]{"device","sdk","abi"})device.put(key,report.opt(key));
                    for(String key:new String[]{"sourceSha","apkSha256"})build.put(key,report.opt(key));
                }catch(org.json.JSONException impossible){throw new IOException(impossible);}
                entry(zip,"player-pilot-device.json",device.toString());
                entry(zip,"player-pilot-build.json",build.toString());
                if(!"COMPLETE_SCREEN_ONLY".equals(report.optString("result")))entry(zip,"player-pilot-partial.json",report.toString());
            }
            copy(zip,directory,"");
            File[] archived=new File(files,"pilot-history").listFiles();
            if(archived!=null)for(File run:archived)if(run.isDirectory()&&run.getName().startsWith("run-"))
                copy(zip,run,"history/"+run.getName()+"/");
        }
    }
}

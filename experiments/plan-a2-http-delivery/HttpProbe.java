package app.grandvisor;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
public class HttpProbe {
    static void check(boolean value,String detail){if(!value)throw new AssertionError(detail);}
    static void field(DataOutputStream out,byte[] value)throws Exception{
        out.writeInt(value.length);out.write(value);
    }
    static byte[] roots(Path ca)throws Exception{
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);out.writeInt(1);field(out,Files.readAllBytes(ca));return bytes.toByteArray();
    }
    static byte[] request(String url)throws Exception{
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);field(out,url.getBytes(StandardCharsets.UTF_8));out.writeInt(0);return bytes.toByteArray();
    }
    static void preempt(int protocol,String origin,boolean body)throws Exception {
        String key=(body?"body-":"headers-")+protocol;
        Path marker=Path.of(System.getenv("A31_STALL_FIXTURE"),key);
        var ready=new java.util.concurrent.CountDownLatch(1);
        // The prefix can arrive before the worker enters its next read.
        // Observe cancellation polls on this JNI thread until it has passed
        // the two read guards and polled the blocked chunk future twice.
        var waiting=new java.util.concurrent.CountDownLatch(4);
        long[] stalled=new long[10];
        Arrays.fill(stalled,-1);
        var probe=new java.util.concurrent.FutureTask<Long>(()->{
            long handle=NativePlanRHttp.openTimed(protocol,request(origin+"/fixture/hold/"+key),false,0,-1,true,stalled);
            if(handle<=0)return handle;
            try{
                check(body,"headers completed before cancellation");
                byte[] first=new byte[1];
                check(NativePlanRHttp.read(handle,first,0,1)==1 && first[0]=='x',"body prefix");
                ready.countDown();
                return (long)NativePlanRHttp.read(handle,first,0,1);
            }finally{check(NativePlanRHttp.closeTimed(handle,stalled),"cancelled response retirement");}
        });
        Thread loader=new Thread(probe,"a31-optional"){
            @Override public boolean isInterrupted(){
                if(Thread.currentThread()==this && ready.getCount()==0)waiting.countDown();
                return super.isInterrupted();
            }
        };
        loader.setDaemon(true);
        loader.start();
        try{
            long until=System.nanoTime()+4_000_000_000L;
            while(!probe.isDone() && System.nanoTime()<until && (!Files.exists(marker)||Files.size(marker)==0))
                Thread.sleep(5);
            check(Files.exists(marker) && Files.readString(marker).equals(new String[]{"1.1","2","3"}[protocol-1]),
                "missing or wrong negotiated protocol "+key);
            if(body){
                check(ready.await(2,java.util.concurrent.TimeUnit.SECONDS),"no prefix "+key);
                check(waiting.await(2,java.util.concurrent.TimeUnit.SECONDS),"no blocked read "+key);
            }
            check(!probe.isDone(),"not stalled "+key);
            long selected=NativePlanRHttp.openWithRole(protocol,request(origin+"/health"),false,0,-1,false);
            check(selected>0,"selected call refused "+key);
            try{
                check(!probe.isDone(),"prefetch ended before cancellation");
                loader.interrupt();
                check(probe.get(2,java.util.concurrent.TimeUnit.SECONDS)==-6L,"wrong interrupt outcome "+key);
                if(body){
                    check(stalled[2]>=0 && stalled[3]==-1 && stalled[7]>=0 && stalled[8]>=2 &&
                          stalled[9]>=0 && stalled[6]>=stalled[7]+stalled[9],"body cancellation "+Arrays.toString(stalled));
                }else{
                    check(stalled[2]==-1 && stalled[3]>=0 && stalled[4]==-1 && stalled[5]==-1 &&
                          stalled[6]==-1,"send cancellation "+Arrays.toString(stalled));
                }
                byte[] bytes=new byte[2];
                int at=0;
                while(at<2){
                    int n=NativePlanRHttp.read(selected,bytes,at,2-at);
                    check(n>0,"mandatory delivery interrupted");
                    at+=n;
                }
                check(Arrays.equals(bytes,new byte[]{'o','k'}),"selected bytes "+key);
            }finally{check(NativePlanRHttp.close(selected),"mandatory retirement");}
        }finally{
            loader.interrupt();
            Files.createFile(marker.resolveSibling(key+".done"));
            loader.join(2000);
        }
        check(!loader.isAlive(),"leaked prefetch loader");
        System.out.println("PASS preemption="+key+" selected=EXACT");
    }

    public static void main(String[] args)throws Exception{
        byte[] certs=roots(Path.of(args[0]));
        int total=4*1024*1024;
        // Hold admitted synthetic GET responses open. Optional pressure
        // must refuse pre-wire while both reserved selected lanes still work.
        check(NativePlanRHttp.prepare(1,certs),"prepare optional limit");
        byte[] probe=request("https://127.0.0.1:"+Integer.parseInt(args[1])+"/health");
        long[] held=new long[12];
        try{
            for(int i=0;i<10;i++){
                held[i]=NativePlanRHttp.openWithRole(1,probe,false,0,-1,true);
                check(held[i]>0,"optional slot "+i);
            }
            long[] busy=new long[10];
            Arrays.fill(busy,-1);
            check(NativePlanRHttp.openTimed(1,probe,false,0,-1,true,busy)==-4,"optional pressure");
            check(busy[0]>=0 && Arrays.stream(busy,1,10).allMatch(v->v==-1),"busy "+Arrays.toString(busy));
            for(int i=10;i<12;i++){
                held[i]=NativePlanRHttp.openWithRole(1,probe,false,0,-1,false);
                check(held[i]>0,"reserved selected slot "+i);
            }
            check(NativePlanRHttp.close(held[0]),"retire optional");
            held[0]=0;
            check(NativePlanRHttp.openWithRole(1,probe,false,0,-1,true)==-4,"reserve remains protected");
        }finally{for(long h:held)if(h>0)check(NativePlanRHttp.close(h),"retire selected/optional");}
        NativePlanRHttp.retire();
        System.out.println("PASS optional pressure preserves two mandatory native slots");
        for(int protocol=1;protocol<=3;protocol++){
            check(NativePlanRHttp.prepare(protocol,certs),"prepare "+protocol);
            long[] spans=new long[10];
            Arrays.fill(spans,-1);
            long h=NativePlanRHttp.openTimed(protocol,request("https://127.0.0.1:"+Integer.parseInt(args[1])+"/fixture/per-stream"),false,0,-1,false,spans);
            check(h>0,"open "+protocol+" handle="+h);
            var meta=new DataInputStream(new ByteArrayInputStream(NativePlanRHttp.metadata(h)));
            check(meta.readInt()==200,"status");
            check(meta.readLong()==total,"length");
            String actual=new String(meta.readNBytes(meta.readInt()),StandardCharsets.UTF_8);
            check(actual.equals(new String[]{"http/1.1","h2","h3"}[protocol-1]),"actual "+actual);
            byte[] target=new byte[65543];
            int received=0;
            try{
                check(NativePlanRHttp.read(h,target,8,65536)==-1,"invalid extent");
                while(received<total){
                    Arrays.fill(target,(byte)0x7f);
                    int n=NativePlanRHttp.read(h,target,7,Math.min(65536,(received%3==0?12345:65536)));
                    check(n>0,"read "+n);
                    check(target[0]==0x7f&&target[6]==0x7f&&target[7+n-1]==(byte)((received+n-1)%251),"boundaries");
                    if(7+n<target.length)check(target[7+n]==0x7f,"write overflow");
                    for(int i=0;i<n;i++)check(target[7+i]==(byte)((received+i)%251),"byte mismatch "+(received+i));
                    received+=n;
                }
                check(NativePlanRHttp.read(h,target,0,5)==-5,"EOF");
            }finally{check(NativePlanRHttp.closeTimed(h,spans),"close");}
            check(spans[0]>=0 && spans[1]>=0 && spans[2]>=0 && spans[3]==-1 && spans[4]>=0 && spans[5]==200,
                "header spans "+Arrays.toString(spans));
            check(spans[6]>=spans[7] && spans[7]>=0 && spans[8]>0 && spans[9]==-1,
                "body spans "+Arrays.toString(spans));
            check(NativePlanRHttp.metrics(protocol)[3]==total,"delivery count");
            String origin="https://127.0.0.1:"+Integer.parseInt(args[1]);
            preempt(protocol,origin,false);
            preempt(protocol,origin,true);
            check(NativePlanRHttp.metrics(protocol)[3]==total+5,"post-cancel delivery count");
            NativePlanRHttp.retire();
            System.out.println("PASS protocol="+actual+" exactBytes="+received);
        }
    }
}

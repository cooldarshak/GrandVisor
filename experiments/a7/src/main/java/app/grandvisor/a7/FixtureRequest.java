package app.grandvisor.a7;

import android.content.res.AssetManager;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import static app.grandvisor.a7.PreviewScreen.us;
import static app.grandvisor.a7.PreviewStage.check;

/** One loopback HTTP response per selection. The server knows only a generated
 * fixture. No URLs, account, keys or user media are accepted by this lab. */
final class FixtureRequest {
    volatile long first, last, available;
    private static final String GET="GET /fixture HTTP/1.0\r\n\r\n";
    void fetch(AssetManager assets, String key, PreviewSource source) throws Exception {
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        try (ServerSocket listener=new ServerSocket(0,1,ip);
             Socket client=new Socket(ip,listener.getLocalPort());
             Socket server=listener.accept()) {
            client.setSoTimeout(3000);
            server.setSoTimeout(3000);
            check(server.getPort()==client.getLocalPort(),"loopback mismatch");
            FutureTask<Integer> sender=new FutureTask<>(()->{
                try (InputStream file=assets.open(key+".mp4")) {
                    for(byte b:GET.getBytes(StandardCharsets.US_ASCII))
                        check(server.getInputStream().read()==b,"request");
                    int length=file.available();
                    check(length>0 && length<=2*1024*1024,"fixture size");
                    byte[] data=new byte[length];
                    new DataInputStream(file).readFully(data);
                    Thread.sleep(480);
                    OutputStream out=server.getOutputStream();
                    out.write(("HTTP/1.0 200 OK\r\nContent-Length: "+length+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    for (int i=0;i<=10;i++) {
                        if (i>0) Thread.sleep(50);
                        int offset=i*length/11;
                        out.write(data,offset,(i+1)*length/11-offset);
                    }
                    server.shutdownOutput();
                    return length;
                }
            });
            new Thread(sender,"a7-local-origin").start();
            client.getOutputStream().write(GET.getBytes(StandardCharsets.US_ASCII));
            BufferedInputStream stream=new BufferedInputStream(client.getInputStream());
            ByteArrayOutputStream header=new ByteArrayOutputStream();
            int end=0;
            while(end!=0x0d0a0d0a) {
                int c=stream.read();
                check(c>=0 && header.size()<128,"response");
                header.write(c);
                end=end<<8|c;
            }
            check(header.toString("US-ASCII").startsWith("HTTP/1.0 200 OK"),"HTTP status");
            ByteArrayOutputStream body=new ByteArrayOutputStream();
            byte[] block=new byte[16384];
            for(int n;(n=stream.read(block))!=-1;) {
                if(first==0) first=us();
                body.write(block,0,n);
                last=us();
            }
            check(body.size()==sender.get(1,TimeUnit.SECONDS),"partial transfer");
            source.received(key,body.toByteArray());
            available=us();
            if (!source.stopped) source.next=key;
        }
    }
}

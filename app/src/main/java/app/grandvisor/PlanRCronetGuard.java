package app.grandvisor;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandlerFactory;
import java.nio.ByteBuffer;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

/** The Media3 adapter still owns range semantics, buffering and callbacks.
 * Limit trial redirects to the original HTTPS origin. Never forward media
 * authorization headers to a different origin or downgrade TLS. */
final class PlanRCronetGuard extends CronetEngine {
    private final CronetEngine delegate;
    private final Consumer<String> negotiated;
    PlanRCronetGuard(CronetEngine delegate, Consumer<String> negotiated) {
        this.delegate=delegate; this.negotiated=negotiated;
    }
    static boolean sameHttpsOrigin(String a,String b) {
        try {
            URI x=URI.create(a), y=URI.create(b);
            return "https".equalsIgnoreCase(x.getScheme()) && "https".equalsIgnoreCase(y.getScheme())
                && x.getHost()!=null && x.getHost().equalsIgnoreCase(y.getHost())
                && (x.getPort()==-1?443:x.getPort())==(y.getPort()==-1?443:y.getPort())
                && y.getUserInfo()==null;
        } catch (IllegalArgumentException e) { return false; }
    }
    @Override public UrlRequest.Builder newUrlRequestBuilder(String url, UrlRequest.Callback callback, Executor executor) {
        if(!sameHttpsOrigin(url,url)) throw new IllegalArgumentException("Plan R requires HTTPS media");
        return delegate.newUrlRequestBuilder(url,new UrlRequest.Callback(){
            @Override public void onRedirectReceived(UrlRequest request,UrlResponseInfo info,String location) throws Exception {
                if(!sameHttpsOrigin(url,location)) throw new IOException("Plan R cross-origin or insecure redirect refused");
                callback.onRedirectReceived(request,info,location);
            }
            @Override public void onResponseStarted(UrlRequest request,UrlResponseInfo info) throws Exception {
                negotiated.accept(info.getNegotiatedProtocol());
                callback.onResponseStarted(request,info);
            }
            @Override public void onReadCompleted(UrlRequest request,UrlResponseInfo info,ByteBuffer buffer) throws Exception {
                callback.onReadCompleted(request,info,buffer);
            }
            @Override public void onSucceeded(UrlRequest request,UrlResponseInfo info){callback.onSucceeded(request,info);}
            @Override public void onFailed(UrlRequest request,UrlResponseInfo info,CronetException error){callback.onFailed(request,info,error);}
            @Override public void onCanceled(UrlRequest request,UrlResponseInfo info){callback.onCanceled(request,info);}
        },executor);
    }
    @Override public String getVersionString(){return delegate.getVersionString();}
    @Override public byte[] getGlobalMetricsDeltas(){return delegate.getGlobalMetricsDeltas();}
    @Override public void shutdown(){throw new UnsupportedOperationException("Shared Cronet owner");}
    @Override public void startNetLogToFile(String path,boolean all){throw new UnsupportedOperationException("No sensitive network logs");}
    @Override public void stopNetLog(){throw new UnsupportedOperationException("No sensitive network logs");}
    @Override public URLConnection openConnection(URL url){throw new UnsupportedOperationException("Media3 requests only");}
    @Override public URLStreamHandlerFactory createURLStreamHandlerFactory(){throw new UnsupportedOperationException("Media3 requests only");}
}

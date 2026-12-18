package app.grandvisor;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;
import java.io.IOException;

/** Present a seekable Android descriptor backed solely by Rust HTTP range reads. */
@androidx.annotation.Keep
final class PlanA25RustStream implements AutoCloseable {
    private final HandlerThread callbacks;
    private final long reader;
    private final ParcelFileDescriptor input;

    PlanA25RustStream(Context context, String url, long size) throws IOException {
        this(context,url,size,null);
    }

    PlanA25RustStream(Context context, String url, long size, ReplayBufferWindow upstream) throws IOException {
        StorageManager storage = context.getSystemService(StorageManager.class);
        if (storage == null) throw new IOException("Seekable Android input unavailable");
        reader = nativeOpen(url, size);
        if (reader <= 0) throw new IOException("Rust range reader unavailable");
        callbacks = new HandlerThread("a25-http-range");
        callbacks.start();
        try {
            input = storage.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                new ProxyFileDescriptorCallback() {
                    @Override public long onGetSize() { return size; }
                    @Override public int onRead(long offset, int count, byte[] output) throws ErrnoException {
                        int read = nativeRead(reader, offset, count, output);
                        if (read < 0) throw new ErrnoException("Rust HTTP range read", OsConstants.EIO);
                        if (upstream != null) upstream.returned(offset, read);
                        return read;
                    }
                    @Override public void onRelease() { nativeClose(reader); }
                }, new Handler(callbacks.getLooper()));
        } catch (IOException | RuntimeException failed) {
            nativeClose(reader);
            callbacks.quitSafely();
            throw new IOException("Seekable Android input could not open", failed);
        }
    }

    int fd() { return input.getFd(); }
    java.io.FileDescriptor descriptor() { return input.getFileDescriptor(); }

    @Override public void close() throws IOException {
        try { input.close(); }
        finally {
            nativeClose(reader);
            callbacks.quitSafely();
            try { callbacks.join(1_500L); }
            catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Rust range callbacks interrupted during retirement", error);
            }
            if (callbacks.isAlive()) throw new IOException("Rust range callbacks still active");
        }
    }

    private static native long nativeOpen(String url, long size);
    private static native int nativeRead(long reader, long offset, int count, byte[] output);
    private static native void nativeClose(long reader);
}

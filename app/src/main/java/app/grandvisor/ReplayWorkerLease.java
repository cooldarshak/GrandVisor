package app.grandvisor;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;

/**
 * File ownership across the app and the comparison process. The kernel
 * releases the lock on death, even if no Android exit reason is available.
 * Never remove the lock file. A new inode would permit a second writer.
 */
final class ReplayWorkerLease implements Closeable {
    private static ReplayWorkerLease held;
    private final RandomAccessFile file;
    private final FileLock lock;

    private ReplayWorkerLease(RandomAccessFile file, FileLock lock) {
        this.file=file;
        this.lock=lock;
    }

    static synchronized ReplayWorkerLease acquire(File directory) throws IOException {
        // Some filesystems release all process locks on the same inode if
        // another descriptor in the same process is opened and closed.
        if (held!=null) return null;
        RandomAccessFile file=new RandomAccessFile(new File(directory,"a23-worker.lock"),"rw");
        try {
            FileLock lock=file.getChannel().tryLock();
            if (lock==null) return null;
            held=new ReplayWorkerLease(file,lock);
            return held;
        } finally {
            if (held==null) file.close();
        }
    }

    @Override public void close() throws IOException {
        synchronized (ReplayWorkerLease.class) {
            if (held!=this) return;
            try { lock.release(); }
            finally {
                try { file.close(); }
                finally { held=null; }
            }
        }
    }
}

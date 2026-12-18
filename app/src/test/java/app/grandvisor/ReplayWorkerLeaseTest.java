package app.grandvisor;

import java.io.File;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ReplayWorkerLeaseTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();

    @Test public void secondOwnerCannotObserveOrRetireAnActiveWriter() throws Exception {
        File dir=temp.newFolder();
        ReplayWorkerLease writer=ReplayWorkerLease.acquire(dir);
        assertNotNull(writer);
        try { assertNull(ReplayWorkerLease.acquire(dir)); }
        finally { writer.close(); }
        try (ReplayWorkerLease reader=ReplayWorkerLease.acquire(dir)) {
            assertNotNull(reader);
            writer.close();
            assertNull(ReplayWorkerLease.acquire(dir));
        }
    }

    @Test public void failedAcquisitionDoesNotPoisonLaterStorageRecovery() throws Exception {
        assertThrows(java.io.IOException.class,()->ReplayWorkerLease.acquire(temp.newFile()));
        try (ReplayWorkerLease recovered=ReplayWorkerLease.acquire(temp.newFolder())) {
            assertNotNull(recovered);
        }
    }
}

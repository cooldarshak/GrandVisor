package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchiveNetworkParallelismTest {
    @Test fun boundedForegroundOnlyOnCapableCoolDevice(){
        val mib=1024L*1024
        assertEquals(8,ArchiveNetworkParallelism.workers(8,8,false,false,1,2048*mib,300*mib))
        assertEquals(4,ArchiveNetworkParallelism.workers(8,8,false,false,3,2048*mib,300*mib))
        assertEquals(4,ArchiveNetworkParallelism.workers(8,8,true,false,1,2048*mib,300*mib))
        assertEquals(4,ArchiveNetworkParallelism.workers(8,8,false,false,-1,2048*mib,300*mib))
        assertEquals(4,ArchiveNetworkParallelism.workers(8,8,false,false,1,2048*mib,100*mib))
        assertEquals(1,ArchiveNetworkParallelism.workers(1,8,false,false,1,2048*mib,300*mib))
    }
}

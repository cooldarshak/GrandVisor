package app.grandvisor

/** OkHttp event-sourced evidence, not a TLS session-cache or QUIC claim.
 * A call can acquire multiple connections due to redirects/retries. Count
 * acquisitions independently of completions and do not retain address data. */
internal class PlanSConnectionEvents {
    data class Snapshot(val dnsStarted:Long,val connectsStarted:Long,val connectsCompleted:Long,
                        val tlsHandshakes:Long,val acquiredAfterConnect:Long,val acquiredWithoutConnect:Long)
    private var dns=0L
    private var connect=0L
    private var complete=0L
    private var tls=0L
    private var fresh=0L
    private var reuse=0L
    private var connectedSinceAcquire=false
    @Synchronized fun dnsStarted(){dns++}
    @Synchronized fun connectStarted(){connect++}
    @Synchronized fun connectCompleted(){complete++;connectedSinceAcquire=true}
    @Synchronized fun tlsCompleted(){tls++}
    @Synchronized fun acquired(){
        if(connectedSinceAcquire)fresh++ else reuse++
        connectedSinceAcquire=false
    }
    @Synchronized fun snapshot()=Snapshot(dns,connect,complete,tls,fresh,reuse)
}
